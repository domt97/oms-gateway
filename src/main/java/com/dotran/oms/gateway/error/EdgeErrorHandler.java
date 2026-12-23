package com.dotran.oms.gateway.error;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import reactor.netty.channel.AbortedException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

/**
 * Turns every failure into an {@link ErrorResponse}: a service that is down → 503 {@code SERVICE_UNAVAILABLE}, too slow
 * → 504 {@code GATEWAY_TIMEOUT}, a body over the limit → 413, anything unexpected → 500. Exception messages are neither
 * answered nor logged: they can quote a URL with its query, a header or an address.
 */
@Component
@Order(-2)
public class EdgeErrorHandler implements ErrorWebExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(EdgeErrorHandler.class);

	private final ErrorResponseWriter writer;

	public EdgeErrorHandler(ErrorResponseWriter writer) {
		this.writer = writer;
	}

	@Override
	public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
		if (exchange.getResponse().isCommitted()) {
			// Too late for an answer: the error goes on, and the server closes the connection, so the browser sees a
			// broken response and never a short one that looks complete.
			if (error instanceof ResponseCutOffException) {
				return Mono.error(error); // reported by the first call (the web filter); this is the second (WebFlux)
			}
			log.warn("Response cut off: route={} cause={}", route(exchange), types(error));
			return Mono.error(new ResponseCutOffException());
		}
		if (ClientGone.happenedOn(exchange)) {
			return Mono.empty(); // nobody is left to answer, and no service failed
		}
		if (PayloadTooLargeException.happenedOn(exchange)) {
			return writer.write(exchange, HttpStatus.CONTENT_TOO_LARGE, ErrorCode.PAYLOAD_TOO_LARGE,
					"Request body too large");
		}
		if (error instanceof AuthUnavailableException unavailable) {
			return writer.write(exchange, HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.AUTH_UNAVAILABLE,
					"The service is unavailable, try again later", unavailable.retryAfterSeconds());
		}
		HttpStatusCode status = classify(error);
		if (status.is4xxClientError()) {
			ErrorCode code = status.value() == 404 ? ErrorCode.NOT_FOUND : ErrorCode.BAD_REQUEST;
			return writer.write(exchange, status, code, status.value() == 404 ? "Not found" : "Bad request");
		}
		if (status == HttpStatus.SERVICE_UNAVAILABLE) {
			log.warn("Service unavailable: route={} cause={}", route(exchange), types(error));
			return writer.write(exchange, status, ErrorCode.SERVICE_UNAVAILABLE,
					"The service is unavailable, try again later");
		}
		if (status == HttpStatus.GATEWAY_TIMEOUT) {
			log.warn("Service too slow: route={} cause={}", route(exchange), types(error));
			return writer.write(exchange, status, ErrorCode.GATEWAY_TIMEOUT, "The service took too long to answer");
		}
		log.error("Unexpected error: route={} cause={}{}", route(exchange), types(error), frames(error));
		return writer.write(exchange, HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR, "Internal error");
	}

	static HttpStatusCode classify(Throwable error) {
		// No free connection: nothing was sent. Spring Cloud Gateway reports it as its own 504, because reactor-pool's
		// exception is a TimeoutException.
		if (hasCause(error, PoolAcquireTimeoutException.class)) {
			return HttpStatus.SERVICE_UNAVAILABLE;
		}
		if (error instanceof ResponseStatusException answered) {
			return answered.getStatusCode();
		}
		if (hasCause(error, TimeoutException.class) || hasCause(error, io.netty.handler.timeout.TimeoutException.class)) {
			return HttpStatus.GATEWAY_TIMEOUT;
		}
		// Refused, unknown host, connect timeout, reset or closed before an answer.
		if (hasCause(error, IOException.class) || hasCause(error, AbortedException.class)) {
			return HttpStatus.SERVICE_UNAVAILABLE;
		}
		return HttpStatus.INTERNAL_SERVER_ERROR;
	}

	private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
		Throwable cause = error;
		for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
			if (type.isInstance(cause)) {
				return true;
			}
		}
		return false;
	}

	private static String route(ServerWebExchange exchange) {
		Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
		return route == null ? "none" : route.getId();
	}

	private static String types(Throwable error) {
		StringBuilder types = new StringBuilder();
		Throwable cause = error;
		for (int depth = 0; cause != null && depth < 5; depth++, cause = cause.getCause()) {
			types.append(depth == 0 ? "" : " < ").append(cause.getClass().getName());
		}
		return types.toString();
	}

	private static String frames(Throwable error) {
		StringBuilder frames = new StringBuilder();
		StackTraceElement[] trace = error.getStackTrace();
		for (int i = 0; i < Math.min(trace.length, 15); i++) {
			frames.append("\n\tat ").append(trace[i]);
		}
		return frames.toString();
	}
}
