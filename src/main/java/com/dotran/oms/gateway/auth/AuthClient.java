package com.dotran.oms.gateway.auth;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import com.dotran.oms.gateway.config.GatewayProperties;
import com.dotran.oms.gateway.edge.RequestId;
import com.dotran.oms.gateway.limit.ClientAddress;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The calls to auth-service ({@code /internal/v1/auth}, workspace integration.md). Each is sent at most once. An answer
 * comes back as it is; no usable answer is an {@link AuthCallException}.
 */
@Component
public class AuthClient {

	static final String CLIENT_IP_HEADER = "X-Oms-Client-Ip";

	private static final Logger log = LoggerFactory.getLogger(AuthClient.class);
	private static final String BASE = "/internal/v1/auth/";

	/** 5xx codes that are an answer and not a broken service. */
	private static final Set<String> HONEST_5XX = Set.of("AUTH_UNAVAILABLE", "PASSWORD_CHANGE_UNKNOWN");

	private final AuthClientConfig.Clients clients;
	private final ServiceTokenHolder serviceToken;
	private final GatewayProperties.Auth settings;
	private final JsonMapper json;
	private final MeterRegistry metrics;
	private final CircuitBreaker signInBreaker;
	private final CircuitBreaker sessionBreaker;
	private final CircuitBreaker signUpBreaker;
	private final CircuitBreaker accountBreaker;

	public AuthClient(AuthClientConfig.Clients clients, ServiceTokenHolder serviceToken, GatewayProperties properties,
			CircuitBreakerRegistry breakers, JsonMapper json, MeterRegistry metrics) {
		this.clients = clients;
		this.serviceToken = serviceToken;
		this.settings = properties.auth();
		this.json = json;
		this.metrics = metrics;
		this.signInBreaker = breakers.circuitBreaker("auth-sign-in");
		this.sessionBreaker = breakers.circuitBreaker("auth-session");
		this.signUpBreaker = breakers.circuitBreaker("auth-sign-up");
		this.accountBreaker = breakers.circuitBreaker("auth-account");
	}

	public Mono<AuthAnswer> signIn(String username, String password, ClientAddress address) {
		return call("sign-ins", clients.signIn(), signInBreaker, settings.signInTimeout(), address,
				json.createObjectNode().put("username", username).put("password", password));
	}

	public Mono<AuthAnswer> refresh(String refreshToken) {
		return call("refreshes", clients.session(), sessionBreaker, settings.refreshTimeout(), null,
				json.createObjectNode().put("refreshToken", refreshToken));
	}

	Mono<AuthAnswer> signOut(String refreshToken) {
		return call("sign-outs", clients.session(), sessionBreaker, settings.signOutTimeout(), null,
				json.createObjectNode().put("refreshToken", refreshToken));
	}

	Mono<AuthAnswer> signUp(String username, String password, ClientAddress address) {
		return call("users", clients.signUp(), signUpBreaker, settings.signUpTimeout(), address,
				json.createObjectNode().put("username", username).put("password", password));
	}

	/** @param userId the session's own, never the browser's */
	Mono<AuthAnswer> changePassword(String userId, String currentPassword, String newPassword, ClientAddress address) {
		return call("users/" + userId + "/password", clients.account(), accountBreaker, settings.passwordTimeout(), address,
				json.createObjectNode().put("currentPassword", currentPassword).put("newPassword", newPassword));
	}

	/** @param userId the session's own, never the browser's */
	Mono<AuthAnswer> signOutEverywhere(String userId) {
		return call("users/" + userId + "/sessions/sign-out", clients.account(), accountBreaker,
				settings.signOutEverywhereTimeout(), null, json.createObjectNode());
	}

	private Mono<AuthAnswer> call(String operation, WebClient client, CircuitBreaker breaker, Duration timeout,
			ClientAddress address, ObjectNode body) {
		return Mono.deferContextual(context -> {
			String token = serviceToken.token();
			if (token == null) {
				log.warn("auth-service not called: operation={} cause=no service token", operation);
				return Mono.error(new AuthCallException(AuthCallException.Reason.NOT_SENT));
			}
			return client.post().uri(settings.url() + BASE + operation).contentType(MediaType.APPLICATION_JSON)
					.accept(MediaType.APPLICATION_JSON).headers(headers -> {
						headers.setBearerAuth(token);
						headers.set(RequestId.HEADER, context.getOrDefault(RequestId.KEY, RequestId.generate()));
						if (address != null) {
							headers.set(CLIENT_IP_HEADER, address.text());
						}
					}).bodyValue(json.writeValueAsBytes(body))
					.exchangeToMono(this::read)
					.timeout(timeout)
					.onErrorMap(error -> error instanceof Exception && !(error instanceof AuthCallException),
							error -> failed(operation, error))
					.transformDeferred(CircuitBreakerOperator.of(breaker))
					.onErrorMap(CallNotPermittedException.class, open -> {
						log.warn("auth-service not called: operation={} cause=breaker open", operation);
						return new AuthCallException(AuthCallException.Reason.NOT_SENT);
					})
					.flatMap(answer -> ownTokenRefused(operation, answer));
		});
	}

	private Mono<AuthAnswer> read(ClientResponse response) {
		int status = response.statusCode().value();
		return response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).flatMap(bytes -> {
			JsonNode body = parse(bytes);
			JsonNode code = body.path("code");
			AuthAnswer answer = new AuthAnswer(status, code.isString() ? code.stringValue() : null,
					retryAfter(response.headers().asHttpHeaders()), body);
			if (status >= 500 && (answer.code() == null || !HONEST_5XX.contains(answer.code()))) {
				log.warn("auth-service failed: status={}", status);
				return Mono.error(new AuthCallException(AuthCallException.Reason.UNKNOWN));
			}
			return Mono.just(answer);
		});
	}

	/** Never a wrong password or an ended session: the gateway's own token or client is wrong. */
	private Mono<AuthAnswer> ownTokenRefused(String operation, AuthAnswer answer) {
		if (!answer.is(401, "UNAUTHENTICATED") && !answer.is(403, "FORBIDDEN")) {
			return Mono.just(answer);
		}
		log.error("auth-service refused the gateway's own token: operation={} status={}", operation, answer.status());
		metrics.counter("gateway.auth_client.refused").increment();
		serviceToken.refused();
		return Mono.error(new AuthCallException(AuthCallException.Reason.TOKEN_REFUSED));
	}

	private static AuthCallException failed(String operation, Throwable error) {
		AuthCallException.Reason reason = notSent(error) ? AuthCallException.Reason.NOT_SENT
				: AuthCallException.Reason.UNKNOWN;
		Throwable cause = error.getCause() == null ? error : error.getCause();
		log.warn("auth-service call failed: operation={} reason={} cause={}", operation, reason,
				cause.getClass().getName());
		return new AuthCallException(reason);
	}

	/** No connection was made, so nothing was sent. Anything else may have reached auth-service. */
	static boolean notSent(Throwable error) {
		Throwable cause = error;
		for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
			if (cause instanceof ConnectException || cause instanceof UnknownHostException
					|| cause instanceof NoRouteToHostException || cause instanceof PoolAcquireTimeoutException
					|| cause instanceof PoolAcquirePendingLimitException) {
				return true;
			}
		}
		return false;
	}

	private JsonNode parse(byte[] bytes) {
		try {
			JsonNode body = bytes.length == 0 ? null : json.readTree(bytes);
			return body == null ? json.createObjectNode() : body;
		}
		catch (JacksonException e) {
			return json.createObjectNode();
		}
	}

	private static Long retryAfter(HttpHeaders headers) {
		String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
		return value != null && value.matches("[0-9]{1,6}") ? Long.valueOf(value) : null;
	}
}
