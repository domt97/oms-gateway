package com.dotran.oms.gateway.auth;

import java.util.Optional;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.error.AuthUnavailableException;
import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;
import com.dotran.oms.gateway.limit.ClientAddress;
import com.dotran.oms.gateway.limit.ClientAddresses;

import reactor.core.publisher.Mono;

/** What the {@code /auth} handlers have in common. */
@Component
class AuthReplies {

	private static final Logger log = LoggerFactory.getLogger(AuthReplies.class);

	private final ClientAddresses addresses;
	private final ServerCsrfTokenRepository csrf;
	private final ErrorResponseWriter errors;

	AuthReplies(ClientAddresses addresses, ServerCsrfTokenRepository csrf, ErrorResponseWriter errors) {
		this.addresses = addresses;
		this.csrf = csrf;
		this.errors = errors;
	}

	/** Goes on with the client's address; 503 when it is unknown. */
	Mono<Void> withAddress(ServerWebExchange exchange, Function<ClientAddress, Mono<Void>> next) {
		ClientAddress address = addresses.of(exchange);
		if (address == null) {
			log.error("The client's address is unknown: check oms.gateway.trusted-proxy-hops");
			return Mono.error(new AuthUnavailableException());
		}
		return next.apply(address);
	}

	/** Counts the attempt before anything about the request is looked at (BR-USR-10), and goes on below the limit. */
	Mono<Void> limited(ServerWebExchange exchange, Function<ClientAddress, Mono<Long>> count,
			Function<ClientAddress, Mono<Void>> next) {
		return withAddress(exchange, address -> count.apply(address).map(Optional::of).defaultIfEmpty(Optional.empty())
				.flatMap(wait -> wait.isPresent() ? tooMany(exchange, wait.get()) : next.apply(address)));
	}

	/** Goes on with a JSON body only. */
	Mono<Void> json(ServerWebExchange exchange, Mono<Void> next) {
		return TwoTexts.isJson(exchange) ? next : errors.write(exchange, HttpStatus.UNSUPPORTED_MEDIA_TYPE,
				ErrorCode.UNSUPPORTED_MEDIA_TYPE, "Content-Type must be application/json");
	}

	Mono<Void> tooMany(ServerWebExchange exchange, Long retryAfter) {
		return errors.write(exchange, HttpStatus.TOO_MANY_REQUESTS, ErrorCode.RATE_LIMITED,
				"Too many attempts, try again later", retryAfter == null ? 60 : retryAfter);
	}

	static Mono<Void> unavailable(Long retryAfter) {
		return Mono.error(retryAfter == null ? new AuthUnavailableException() : new AuthUnavailableException(retryAfter));
	}

	Mono<Void> newCsrfToken(ServerWebExchange exchange) {
		return csrf.generateToken(exchange).flatMap(token -> csrf.saveToken(exchange, token));
	}
}
