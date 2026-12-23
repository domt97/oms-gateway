package com.dotran.oms.gateway.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.config.GatewayProperties;
import com.dotran.oms.gateway.error.AuthUnavailableException;
import com.dotran.oms.gateway.limit.ClientAddress;
import com.dotran.oms.gateway.session.Detached;
import com.dotran.oms.gateway.session.StaffSession;
import com.dotran.oms.gateway.session.StaffSessions;
import com.dotran.oms.gateway.session.TokenStore;
import com.dotran.oms.gateway.session.Tokens;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * A sign-in from the moment auth-service is asked. From then on the browser learns one of two things about the password:
 * a session, or the one refusal, always after the same time. Whatever fails in between is that refusal too: a 503 would
 * tell that the password was right.
 */
@Component
class SignInFlow {

	sealed interface Outcome {
	}

	record SignedIn(StaffSession session) implements Outcome {
	}

	/** Wrong credentials, or anything that must look like it. */
	record Refused() implements Outcome {
	}

	/** An answer that says nothing about the password, sent on as it is. */
	record Relayed(int status, String code, Long retryAfter) implements Outcome {
	}

	private static final Logger log = LoggerFactory.getLogger(SignInFlow.class);
	private static final Pattern USER_ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

	private final AuthClient auth;
	private final StaffSessions sessions;
	private final TokenStore tokens;
	private final SessionEnder ender;
	private final MeterRegistry metrics;
	private final Duration refusalTime;
	private final Duration storeDeadline;

	SignInFlow(AuthClient auth, StaffSessions sessions, TokenStore tokens, SessionEnder ender, MeterRegistry metrics,
			GatewayProperties properties) {
		this.auth = auth;
		this.sessions = sessions;
		this.tokens = tokens;
		this.ender = ender;
		this.metrics = metrics;
		this.refusalTime = properties.signIn().refusalTime();
		this.storeDeadline = properties.signIn().storeDeadline();
	}

	/** @param existingId the browser's session cookie, or null */
	Mono<Outcome> signIn(Credentials credentials, ClientAddress address, String existingId) {
		Mono<StaffSession> existing = existingId == null ? Mono.empty() : sessions.find(existingId);
		return existing.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()).flatMap(before -> {
			AtomicBoolean browserGone = new AtomicBoolean();
			long asked = System.nanoTime();
			// Not cancelled with the request: a session opened at the identity provider is kept or ended, never forgotten.
			return Detached.run(attempt(credentials, address, before.orElse(null), browserGone))
					.doOnCancel(() -> browserGone.set(true))
					.flatMap(outcome -> outcome instanceof Refused ? Mono.delay(left(asked)).thenReturn(outcome)
							: Mono.just(outcome));
		}).doOnNext(outcome -> metrics.counter("gateway.sign_in", "outcome", switch (outcome) {
			case SignedIn in -> "signed_in";
			case Refused no -> "refused";
			case Relayed as -> as.code().toLowerCase(java.util.Locale.ROOT);
		}).increment());
	}

	private Duration left(long asked) {
		Duration left = refusalTime.minusNanos(System.nanoTime() - asked);
		return left.isNegative() ? Duration.ZERO : left;
	}

	private Mono<Outcome> attempt(Credentials credentials, ClientAddress address, StaffSession before,
			AtomicBoolean browserGone) {
		Instant asked = Instant.now();
		return auth.signIn(credentials.username(), credentials.password(), address)
				.flatMap(answer -> decide(answer, asked, before, browserGone))
				.onErrorResume(AuthCallException.class, failed -> failed.reason() == AuthCallException.Reason.UNKNOWN
						? Mono.just(new Refused()) : Mono.error(new AuthUnavailableException()))
				.onErrorResume(error -> error instanceof Exception && !(error instanceof AuthUnavailableException), error -> {
					log.error("A sign-in failed unexpectedly: cause={}", error.getClass().getName());
					return Mono.just(new Refused());
				});
	}

	private Mono<Outcome> decide(AuthAnswer answer, Instant asked, StaffSession before, AtomicBoolean browserGone) {
		if (answer.status() == 200) {
			return store(answer, asked, before, browserGone);
		}
		if (answer.is(429, "RATE_LIMITED") || answer.is(503, "AUTH_UNAVAILABLE") || answer.is(400, "VALIDATION")
				|| answer.is(413, "PAYLOAD_TOO_LARGE") || answer.is(415, "UNSUPPORTED_MEDIA_TYPE")) {
			return Mono.just(new Relayed(answer.status(), answer.code(), answer.retryAfter()));
		}
		if (!answer.is(401, "INVALID_CREDENTIALS")) {
			log.error("Unexpected answer to a sign-in: status={} code={}", answer.status(), answer.code());
		}
		return Mono.just(new Refused());
	}

	private Mono<Outcome> store(AuthAnswer answer, Instant asked, StaffSession before, AtomicBoolean browserGone) {
		String userId = answer.text("userId");
		String displayName = answer.text("displayName");
		Tokens granted = answer.tokens(asked);
		if (granted == null || userId == null || !USER_ID.matcher(userId).matches() || displayName == null) {
			log.error("Unusable answer to a sign-in: the session is not opened");
			if (answer.text("refreshToken") != null) {
				ender.end(answer.text("refreshToken"));
			}
			return Mono.just(new Refused());
		}
		return Mono.defer(() -> tokens.create(granted))
				.flatMap(setId -> sessions.signedIn(before == null ? null : before.id(), userId, displayName, setId))
				.timeout(storeDeadline)
				.<Outcome>map(session -> {
					if (before != null) {
						ender.endSet(before.tokenSetId());
					}
					if (browserGone.get()) {
						ender.endSet(session.tokenSetId()); // nobody received the cookie
					}
					return new SignedIn(session);
				})
				.onErrorResume(Exception.class, error -> { // whatever it is: the password was right
					log.error("A new session was not stored: cause={}", error.getClass().getName());
					metrics.counter("gateway.sign_in.store_failed").increment();
					ender.end(granted.refreshToken());
					return Mono.just(new Refused());
				});
	}
}
