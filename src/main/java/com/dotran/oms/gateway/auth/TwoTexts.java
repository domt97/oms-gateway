package com.dotran.oms.gateway.auth;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the two texts of an {@code /auth} request's JSON body. */
@Component
class TwoTexts {

	/** Not a JSON object with both texts. Without a cause: a parser's message can quote the password. */
	static class MalformedException extends RuntimeException {
		MalformedException() {
			super("Malformed body", null, false, false);
		}
	}

	/** The body is a few bytes: a body that takes longer is no browser waiting for an answer. */
	private static final Duration LIMIT = Duration.ofSeconds(10);

	private final JsonMapper json;

	TwoTexts(JsonMapper json) {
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

	/** {@link MalformedException} when it is no object with both texts. */
	<T> Mono<T> read(ServerWebExchange exchange, String first, String second, BiFunction<String, String, T> made) {
		return DataBufferUtils.join(exchange.getRequest().getBody()).map(buffer -> {
			byte[] bytes = new byte[buffer.readableByteCount()];
			buffer.read(bytes);
			DataBufferUtils.release(buffer);
			return parse(bytes, first, second, made);
		}).timeout(LIMIT).onErrorMap(TimeoutException.class, slow -> new MalformedException())
				.switchIfEmpty(Mono.error(MalformedException::new));
	}

	private <T> T parse(byte[] bytes, String first, String second, BiFunction<String, String, T> made) {
		try {
			JsonNode body = json.readTree(bytes);
			JsonNode one = body.path(first);
			JsonNode two = body.path(second);
			if (one.isString() && two.isString()) {
				return made.apply(one.stringValue(), two.stringValue());
			}
		}
		catch (JacksonException e) {
			// below
		}
		throw new MalformedException();
	}
}
