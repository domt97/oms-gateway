package com.dotran.oms.gateway.error;

import java.time.Instant;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.edge.RequestId;

import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/** Writes every error the gateway itself answers. The response must not be committed yet. */
@Component
public class ErrorResponseWriter {

	/** The gateway's own 503s: a service is down (plan 7d). */
	private static final long RETRY_AFTER_SECONDS = 5;

	private final JsonMapper json;

	public ErrorResponseWriter(JsonMapper json) {
		this.json = json;
	}

	public Mono<Void> write(ServerWebExchange exchange, HttpStatusCode status, ErrorCode code, String message) {
		return write(exchange, status, code, message, status.value() == 503 ? RETRY_AFTER_SECONDS : 0);
	}

	/** @param retryAfterSeconds 0: no {@code Retry-After} */
	public Mono<Void> write(ServerWebExchange exchange, HttpStatusCode status, ErrorCode code, String message,
			long retryAfterSeconds) {
		return Mono.defer(() -> {
			ServerHttpResponse response = exchange.getResponse();
			byte[] body = json.writeValueAsBytes(new ErrorResponse(Instant.now(), status.value(), message, null,
					exchange.getRequest().getURI().getRawPath(), code.name()));
			response.setStatusCode(status);
			HttpHeaders headers = response.getHeaders();
			// A service's headers may already be here (it failed before the first body byte): none of them may describe
			// this body.
			headers.clear();
			headers.set(RequestId.HEADER, RequestId.of(exchange));
			headers.setContentType(MediaType.APPLICATION_JSON);
			headers.setContentLength(body.length);
			headers.setCacheControl(CacheControl.noStore());
			if (retryAfterSeconds > 0) {
				headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
			}
			DataBuffer buffer = response.bufferFactory().wrap(body);
			return response.writeWith(Mono.just(buffer));
		});
	}
}
