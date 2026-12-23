package com.dotran.oms.gateway.auth;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@code {username, password}} as the browser sent it. auth-service checks the values. */
record Credentials(String username, String password) {

	@Override
	public String toString() {
		return "Credentials[redacted]";
	}

	/** Not a JSON object with both texts. Without a cause: a parser's message can quote the password. */
	static class MalformedException extends RuntimeException {
		MalformedException() {
			super("Malformed credentials", null, false, false);
		}
	}

	@Component
	static class Reader {

		/** A sign-in is a few bytes: a body that takes longer is no browser waiting for an answer. */
		private static final Duration LIMIT = Duration.ofSeconds(10);

		private final JsonMapper json;

		Reader(JsonMapper json) {
			this.json = json;
		}

		static boolean isJson(ServerWebExchange exchange) {
			try {
				MediaType type = exchange.getRequest().getHeaders().getContentType();
				return type != null && type.isConcrete() && MediaType.APPLICATION_JSON.isCompatibleWith(type);
			}
			catch (RuntimeException e) {
				return false;
			}
		}

		Mono<Credentials> read(ServerWebExchange exchange) {
			return DataBufferUtils.join(exchange.getRequest().getBody()).map(buffer -> {
				byte[] bytes = new byte[buffer.readableByteCount()];
				buffer.read(bytes);
				DataBufferUtils.release(buffer);
				return parse(bytes);
			}).timeout(LIMIT).onErrorMap(TimeoutException.class, slow -> new MalformedException())
					.switchIfEmpty(Mono.error(MalformedException::new));
		}

		private Credentials parse(byte[] bytes) {
			try {
				JsonNode body = json.readTree(bytes);
				JsonNode username = body.path("username");
				JsonNode password = body.path("password");
				if (username.isString() && password.isString()) {
					return new Credentials(username.stringValue(), password.stringValue());
				}
			}
			catch (JacksonException e) {
				// below
			}
			throw new MalformedException();
		}
	}
}
