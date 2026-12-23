package com.dotran.oms.gateway.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.error.AuthUnavailableException;
import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.limit.ClientAddress;
import com.dotran.oms.gateway.session.Detached;
import com.dotran.oms.gateway.session.GatewayRedis;
import com.dotran.oms.gateway.session.StaffSession;
import com.dotran.oms.gateway.session.StaffSessions;
import com.dotran.oms.gateway.session.TokenStore;
import com.dotran.oms.gateway.session.Tokens;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * A password change (BR-USR-11). Only the answers auth-service pins as "not changed" keep the session as it is; after
 * any other the password may be a new one, and the session ends. One change at a time per user, across all instances.
 */
@Component
class PasswordChangeFlow {

	sealed interface Outcome {
	}

	/** @param session the session under its new id, or null: the user signs in again */
	record Changed(StaffSession session, boolean otherSessionsSignedOut) implements Outcome {
	}

	/** Not changed, and the session is kept. */
	record NotChanged(int status, ErrorCode code, Long retryAfter) implements Outcome {
	}

	/** Not changed; the session is over. */
	record SessionOver() implements Outcome {
	}

	record InProgress() implements Outcome {
	}

	/** Maybe changed; the session is over. */
	record Unknown(Long retryAfter) implements Outcome {
	}

	private static final Logger log = LoggerFactory.getLogger(PasswordChangeFlow.class);

	/** To store the new session, so that all of it stays inside the lease. */
	private static final Duration STORE_LIMIT = Duration.ofSeconds(2);

	private final AuthClient auth;
	private final StaffSessions sessions;
	private final TokenStore tokens;
	private final SessionEnder ender;
	private final MeterRegistry metrics;

	PasswordChangeFlow(AuthClient auth, StaffSessions sessions, TokenStore tokens, SessionEnder ender,
			MeterRegistry metrics) {
		this.auth = auth;
		this.sessions = sessions;
		this.tokens = tokens;
		this.ender = ender;
		this.metrics = metrics;
	}

	Mono<Outcome> change(StaffSession session, NewPassword passwords, ClientAddress address) {
		// No secret, only different for every owner.
		String owner = new UUID(ThreadLocalRandom.current().nextLong(), ThreadLocalRandom.current().nextLong()).toString();
		AtomicBoolean browserGone = new AtomicBoolean();
		// Not cancelled with the request: once auth-service is asked, the session must follow what it did.
		return Detached.run(tokens.leasePasswordChange(session.userId(), owner)
				// The lease may have been taken although the answer was lost.
				.onErrorResume(AuthUnavailableException.class, failed -> tokens
						.releasePasswordChange(session.userId(), owner).onErrorComplete().then(Mono.error(failed)))
				.flatMap(leased -> leased
				? leased(session, passwords, address, browserGone).materialize()
						.flatMap(result -> tokens.releasePasswordChange(session.userId(), owner).onErrorComplete()
								.thenReturn(result))
						.<Outcome>dematerialize()
				: Mono.just(new InProgress()))
				.doOnNext(outcome -> count(name(outcome)))
				.doOnError(AuthUnavailableException.class, failed -> count("unavailable")))
				.doOnCancel(() -> browserGone.set(true));
	}

	private Mono<Outcome> leased(StaffSession session, NewPassword passwords, ClientAddress address,
			AtomicBoolean browserGone) {
		// Read again: a change that just finished has moved the session on (a form sent twice). Asking auth-service with
		// the password that was current before would count as a wrong one.
		// The refresh token now: ending the session later must not depend on Redis alone.
		return sessions.find(session.id()).flatMap(now -> tokens.refreshToken(now.tokenSetId())
				.flatMap(refreshToken -> ask(new Old(now, refreshToken), passwords, address, browserGone)))
				.switchIfEmpty(Mono.fromSupplier(SessionOver::new));
	}

	/** The session a change began with, and the refresh token it then had. */
	private record Old(StaffSession session, String refreshToken) {
		@Override
		public String toString() {
			return "Old[redacted]";
		}
	}

	private Mono<Outcome> ask(Old old, NewPassword passwords, ClientAddress address,
			AtomicBoolean browserGone) {
		Instant asked = Instant.now();
		return auth.changePassword(old.session().userId(), passwords.currentPassword(), passwords.newPassword(), address)
				// Nothing was sent, or the gateway's own token was refused: nothing was changed.
				.onErrorMap(error -> error instanceof AuthCallException failed
						&& failed.reason() != AuthCallException.Reason.UNKNOWN, error -> new AuthUnavailableException())
				.flatMap(answer -> decide(answer, asked, old, browserGone).onErrorResume(Exception.class,
						error -> unexpected(old, error)))
				.onErrorResume(AuthCallException.class, noAnswer -> unknown(old, null))
				.onErrorResume(error -> error instanceof Exception && !(error instanceof AuthUnavailableException),
						error -> unexpected(old, error));
	}

	/** The "not changed" list is auth-service's contract (its {@code AuthControllerSliceTest.changePasswordAllowList}). */
	private Mono<Outcome> decide(AuthAnswer answer, Instant asked, Old old, AtomicBoolean browserGone) {
		if (answer.status() == 200 && "CHANGED".equals(answer.text("outcome"))) {
			return changed(answer, asked, old, browserGone);
		}
		if (answer.status() == 200 && "CHANGED_SIGNED_OUT".equals(answer.text("outcome"))) {
			return end(old).thenReturn(new Changed(null, othersSignedOut(answer)));
		}
		if (answer.is(400, "VALIDATION")) {
			return Mono.just(new NotChanged(400, ErrorCode.VALIDATION, null));
		}
		if (answer.is(422, "CURRENT_PASSWORD_INVALID")) {
			return Mono.just(new NotChanged(422, ErrorCode.CURRENT_PASSWORD_INVALID, null));
		}
		if (answer.is(422, "PASSWORD_POLICY")) {
			return Mono.just(new NotChanged(422, ErrorCode.PASSWORD_POLICY, null));
		}
		if (answer.is(429, "RATE_LIMITED")) {
			return Mono.just(new NotChanged(429, ErrorCode.RATE_LIMITED, answer.retryAfter()));
		}
		if (answer.is(503, "AUTH_UNAVAILABLE")) {
			return Mono.just(new NotChanged(503, ErrorCode.AUTH_UNAVAILABLE, answer.retryAfter()));
		}
		if (answer.is(413, "PAYLOAD_TOO_LARGE") || answer.is(415, "UNSUPPORTED_MEDIA_TYPE")) {
			log.error("auth-service refused the gateway's request: status={}", answer.status());
			return Mono.just(new NotChanged(503, ErrorCode.AUTH_UNAVAILABLE, null));
		}
		if (answer.is(401, "SESSION_ENDED")) {
			return end(old).thenReturn(new SessionOver());
		}
		if (!answer.is(503, "PASSWORD_CHANGE_UNKNOWN")) {
			log.error("Unexpected answer to a password change: status={} code={}", answer.status(), answer.code());
		}
		return unknown(old, answer.retryAfter());
	}

	private Mono<Outcome> changed(AuthAnswer answer, Instant asked, Old old, AtomicBoolean browserGone) {
		boolean others = othersSignedOut(answer);
		Tokens granted = answer.tokens(asked);
		if (granted == null) {
			log.error("Unusable tokens after a password change: the user signs in again");
			if (answer.text("refreshToken") != null) {
				ender.end(answer.text("refreshToken"));
			}
			return end(old).thenReturn(new Changed(null, others));
		}
		return Mono.defer(() -> tokens.create(granted)).retryWhen(GatewayRedis.SHORT_FAILURE)
				.flatMap(setId -> sessions.passwordChanged(old.session(), setId).flatMap(now -> {
					ender.endSet(old.session().tokenSetId(), old.refreshToken());
					if (!browserGone.get()) {
						return Mono.just(now);
					}
					ender.endSet(setId, granted.refreshToken()); // nobody received the cookie
					return sessions.delete(now).onErrorComplete().thenReturn(now);
				}).switchIfEmpty(Mono.fromRunnable(() -> ender.endSet(setId, granted.refreshToken())))) // signed out, or in again, meanwhile
				.timeout(STORE_LIMIT)
				.<Outcome>map(now -> new Changed(now, others))
				.onErrorResume(Exception.class, error -> {
					log.error("The session was not stored after a password change: cause={}", error.getClass().getName());
					metrics.counter("gateway.password_change.store_failed").increment();
					ender.end(granted.refreshToken());
					return end(old).then(Mono.empty());
				})
				.defaultIfEmpty(new Changed(null, others));
	}

	private Mono<Outcome> unexpected(Old old, Throwable error) {
		log.error("A password change failed unexpectedly: cause={}", error.getClass().getName());
		return unknown(old, null);
	}

	private Mono<Outcome> unknown(Old old, Long retryAfter) {
		return end(old).thenReturn(new Unknown(retryAfter));
	}

	/**
	 * Ends the session here and at the identity provider, each also when the other fails: auth-service may not have
	 * signed it out. Never fails itself. A session Redis kept then lasts until its access token ends
	 * (5 minutes), unless auth-service cannot be reached either ({@code gateway.session.end.failed}).
	 */
	private Mono<Void> end(Old old) {
		return Mono.defer(() -> sessions.delete(old.session())).retryWhen(GatewayRedis.SHORT_FAILURE).onErrorResume(Exception.class, failed -> {
			ender.notDeleted(failed);
			return Mono.empty();
		}).then(Mono.fromRunnable(() -> ender.endSet(old.session().tokenSetId(), old.refreshToken())));
	}

	/** Anything but a clear yes is a no: the user is then told to sign out everywhere. */
	private static boolean othersSignedOut(AuthAnswer answer) {
		return answer.body().path("otherSessionsSignedOut").asBoolean(false);
	}

	private static String name(Outcome outcome) {
		return switch (outcome) {
			case Changed changed -> changed.session() == null ? "changed_signed_out" : "changed";
			case NotChanged no -> no.code().name().toLowerCase(java.util.Locale.ROOT);
			case SessionOver over -> "session_over";
			case InProgress other -> "in_progress";
			case Unknown maybe -> "unknown";
		};
	}

	private void count(String outcome) {
		metrics.counter("gateway.password_change", "outcome", outcome).increment();
	}
}
