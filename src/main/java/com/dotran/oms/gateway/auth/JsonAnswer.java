package com.dotran.oms.gateway.auth;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/** The answers of {@code /auth/**} that are no error. */
@Component
class JsonAnswer {

	/** What the browser learns about the signed-in user. */
	record User(String userId, String displayName) {
	}

	private final JsonMapper json;

	JsonAnswer(JsonMapper json) {
		this.json = json;
	}

	Mono<Void> ok(ServerWebExchange exchange, User user) {
		return Mono.defer(() -> {
			byte[] body = json.writeValueAsBytes(user);
			ServerHttpResponse response = exchange.getResponse();
			response.setStatusCode(HttpStatus.OK);
			response.getHeaders().setCacheControl(CacheControl.noStore());
			response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
			response.getHeaders().setContentLength(body.length);
			return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
		});
	}

	Mono<Void> noContent(ServerWebExchange exchange) {
		return Mono.defer(() -> {
			exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
			exchange.getResponse().getHeaders().setCacheControl(CacheControl.noStore());
			return exchange.getResponse().setComplete();
		});
	}
}
