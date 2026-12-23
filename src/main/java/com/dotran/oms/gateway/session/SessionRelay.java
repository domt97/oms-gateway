package com.dotran.oms.gateway.session;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.auth.AuthAnswer;
import com.dotran.oms.gateway.auth.AuthCallException;
import com.dotran.oms.gateway.auth.AuthClient;
import com.dotran.oms.gateway.auth.SessionEnder;
import com.dotran.oms.gateway.error.AuthUnavailableException;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * From the browser's cookie to the access token a service receives. Refreshes the tokens when less than
 * {@link #REFRESH_BELOW} is left. The identity provider accepts each refresh token once, so at most one refresh of a set
 * runs at a time across all instances (a lease in Redis) and none is ever retried.
 */
@Component
public class SessionRelay {

	/** The signed-in user of a request and the token to send on. */
	public record Access(StaffSession session, String accessToken) {
		@Override
		public String toString() {
			return "Access[redacted]";
		}
	}

	static final Duration REFRESH_BELOW = Duration.ofSeconds(60);

	/** While another request refreshes, the current token is still sent on when it has more than this left. */
	static final Duration USABLE_ABOVE = Duration.ofSeconds(5);

	/** At most 1.7 s with Redis's own timeouts: with the longest refresh call still inside the lease. */
	private static final Retry STORE_AGAIN = Retry.fixedDelay(3, Duration.ofMillis(300))
			.filter(AuthUnavailableException.class::isInstance).onRetryExhaustedThrow((spec, signal) -> signal.failure());

	private static final Duration POLL = Duration.ofMillis(50);
	private static final String ATTRIBUTE = SessionRelay.class.getName();
	private static final Logger log = LoggerFactory.getLogger(SessionRelay.class);

	private final SessionCookie cookie;
	private final StaffSessions sessions;
	private final TokenStore tokens;
	private final AuthClient auth;
	private final SessionEnder ender;
	private final MeterRegistry metrics;

	public SessionRelay(SessionCookie cookie, StaffSessions sessions, TokenStore tokens, AuthClient auth,
			SessionEnder ender, MeterRegistry metrics) {
		this.cookie = cookie;
		this.sessions = sessions;
		this.tokens = tokens;
		this.auth = auth;
		this.ender = ender;
		this.metrics = metrics;
	}

	/** What {@link #authenticate} found, or null: then no token may be sent on. */
	public static Access of(ServerWebExchange exchange) {
		return exchange.getAttribute(ATTRIBUTE);
	}

	/** True with a valid session, whose {@link Access} is then on the exchange. {@link AuthUnavailableException} when unknown. */
	public Mono<Boolean> authenticate(ServerWebExchange exchange) {
		String id = cookie.read(exchange);
		if (id == null) {
			return Mono.just(false);
		}
		return current(id).doOnNext(access -> exchange.getAttributes().put(ATTRIBUTE, access)).hasElement();
	}

	private Mono<Access> current(String sessionId) {
		return sessions.find(sessionId).flatMap(session -> read(session)
				.flatMap(set -> set.tokens().accessLeft().compareTo(REFRESH_BELOW) > 0 ? Mono.just(access(session, set))
						: refresh(session, set)));
	}

	/** The session's tokens; empty, and the session deleted, when it has none or they do not open. */
	private Mono<TokenStore.Stored> read(StaffSession session) {
		return tokens.read(session.tokenSetId())
				.onErrorResume(TokenCipher.UnreadableException.class,
						unreadable -> tokens.delete(session.tokenSetId()).then(Mono.empty()))
				.switchIfEmpty(Mono.defer(() -> sessions.delete(session).then(Mono.empty())));
	}

	private Mono<Access> refresh(StaffSession session, TokenStore.Stored set) {
		// No secret, only different for every owner.
		String owner = new UUID(ThreadLocalRandom.current().nextLong(), ThreadLocalRandom.current().nextLong()).toString();
		// Not cancelled with the request: once the identity provider has replaced the refresh token, a browser that
		// closes the page must not keep the gateway from storing the new one.
		// Waiting for another request's refresh happens outside: it ends with the request.
		return Detached.run(tokens.lease(set.setId(), owner).flatMap(leased -> leased
				? refreshLeased(session).materialize()
						.flatMap(result -> tokens.release(set.setId(), owner).onErrorComplete()
								.thenReturn(Mono.just(result).<Access>dematerialize()))
				: Mono.just(whileAnotherRefreshes(session, set)))).flatMap(result -> result);
	}

	private Mono<Access> refreshLeased(StaffSession session) {
		// Read again: the one who held the lease before may have just stored a new set.
		return read(session).flatMap(set -> {
			if (set.tokens().accessLeft().compareTo(REFRESH_BELOW) > 0) {
				return Mono.just(access(session, set));
			}
			Instant asked = Instant.now();
			return auth.refresh(set.tokens().refreshToken())
					.flatMap(answer -> refreshed(session, set, answer, asked))
					.onErrorResume(AuthCallException.class, failed -> withoutRefresh(session, set));
		});
	}

	private Mono<Access> refreshed(StaffSession session, TokenStore.Stored set, AuthAnswer answer, Instant asked) {
		if (answer.is(401, "SESSION_ENDED")) {
			return refused(session, set);
		}
		Tokens fresh = answer.status() == 200 ? answer.tokens(asked) : null;
		if (fresh == null) {
			log.warn("Refresh failed: status={} code={}", answer.status(), answer.code());
			return withoutRefresh(session, set);
		}
		if (!session.userId().equals(answer.text("userId"))) {
			log.error("A refresh answered another user: the session ends");
			count("other_user");
			ender.end(fresh.refreshToken());
			return tokens.delete(set.setId()).then(sessions.delete(session)).then(Mono.empty());
		}
		// The old refresh token is worthless now: a short Redis failure must not lose the new one. Storing twice is
		// harmless: when the first attempt did reach Redis, the second finds the next generation there.
		return tokens.replace(set, fresh).retryWhen(STORE_AGAIN).flatMap(replaced -> {
			if (replaced) {
				count("refreshed");
				return Mono.just(new Access(session, fresh.accessToken()));
			}
			// Signed out, or signed in again, while the refresh ran.
			count("moved_on");
			return again(session).switchIfEmpty(Mono.defer(() -> {
				ender.end(fresh.refreshToken());
				return Mono.empty();
			}));
		});
	}

	private Mono<Access> refused(StaffSession session, TokenStore.Stored set) {
		return tokens.endRefused(session, set).flatMap(result -> switch (result) {
			case ENDED -> {
				count("refused");
				metrics.counter("gateway.refresh.refused").increment();
				log.warn("Refresh refused: the session ends");
				// The refused token still ends the session that is open at the identity provider (ADR 0009).
				ender.end(set.tokens().refreshToken());
				yield Mono.empty();
			}
			case MOVED_ON -> again(session);
			case PASSWORD_CHANGING -> Mono.error(new AuthUnavailableException(2));
		});
	}

	/** auth-service cannot be asked now: the current token is good until it ends. */
	private Mono<Access> withoutRefresh(StaffSession session, TokenStore.Stored set) {
		count("unavailable");
		return set.tokens().accessLeft().isPositive() ? Mono.just(access(session, set))
				: Mono.error(new AuthUnavailableException());
	}

	/** What the session holds now, without another refresh. */
	private Mono<Access> again(StaffSession session) {
		return sessions.find(session.id()).flatMap(now -> read(now).flatMap(set -> set.tokens().accessLeft().isPositive()
				? Mono.just(access(now, set)) : Mono.error(new AuthUnavailableException(1))));
	}

	private Mono<Access> whileAnotherRefreshes(StaffSession session, TokenStore.Stored set) {
		if (set.tokens().accessLeft().compareTo(USABLE_ABOVE) > 0) {
			return Mono.just(access(session, set));
		}
		return awaitNewSet(session, set, Instant.now().plus(TokenStore.LEASE));
	}

	private Mono<Access> awaitNewSet(StaffSession session, TokenStore.Stored old, Instant until) {
		return tokens.leaseState(old.setId()).flatMap(state -> {
			if (state.generation() != old.generation()) {
				return again(session);
			}
			if (!state.held() || Instant.now().isAfter(until)) {
				return Mono.error(new AuthUnavailableException(1));
			}
			return Mono.delay(POLL).then(Mono.defer(() -> awaitNewSet(session, old, until)));
		});
	}

	private static Access access(StaffSession session, TokenStore.Stored set) {
		return new Access(session, set.tokens().accessToken());
	}

	private void count(String outcome) {
		metrics.counter("gateway.refresh", "outcome", outcome).increment();
	}
}
