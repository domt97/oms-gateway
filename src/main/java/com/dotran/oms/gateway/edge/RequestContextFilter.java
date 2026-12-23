package com.dotran.oms.gateway.edge;

import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.dotran.oms.gateway.error.ClientGone;
import com.dotran.oms.gateway.error.EdgeErrorHandler;
import com.dotran.oms.gateway.logging.UserId;

import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * The outermost filter: gives the request its id (response header, Reactor context, so every log line has it), answers
 * the errors of everything inside it, and writes one line per request: method, path, status, duration. Never the query
 * string, a header or an address.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestContextFilter implements WebFilter {

	static final int MAX_LOGGED_PATH = 512;

	private static final Logger log = LoggerFactory.getLogger("oms.gateway.request");

	private final ManagementPort managementPort;
	private final EdgeErrorHandler errors;

	public RequestContextFilter(ManagementPort managementPort, EdgeErrorHandler errors) {
		this.managementPort = managementPort;
		this.errors = errors;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		if (managementPort.received(exchange.getRequest())) {
			return chain.filter(exchange);
		}
		long start = System.nanoTime();
		String requestId = RequestId.of(exchange);
		exchange.getResponse().getHeaders().set(RequestId.HEADER, requestId);
		AtomicReference<Throwable> cutOff = new AtomicReference<>();
		return Mono.defer(() -> chain.filter(exchange))
				.onErrorResume(error -> Mono.defer(() -> errors.handle(exchange, error))
						.contextWrite(context -> UserId.in(context, exchange)))
				.doOnError(cutOff::set)
				.doFinally(signal -> logRequest(exchange, requestId, start, signal, cutOff.get()))
				.contextWrite(context -> context.put(RequestId.KEY, requestId));
	}

	private static void logRequest(ServerWebExchange exchange, String requestId, long start, SignalType signal,
			Throwable cutOff) {
		String path = exchange.getRequest().getURI().getRawPath();
		if (path != null && path.length() > MAX_LOGGED_PATH) {
			path = path.substring(0, MAX_LOGGED_PATH) + "...";
		}
		HttpStatusCode status = exchange.getResponse().getStatusCode();
		String outcome = status == null ? "200" : Integer.toString(status.value());
		if (signal == SignalType.CANCEL || ClientGone.happenedOn(exchange)) {
			outcome = "client-closed";
		}
		else if (cutOff != null) {
			outcome += " cut-off";
		}
		// Explicit, so the line has its id whatever thread ends the request.
		String userId = UserId.of(exchange);
		try (MDC.MDCCloseable ignored = MDC.putCloseable(RequestId.KEY, requestId);
				MDC.MDCCloseable user = userId == null ? null : MDC.putCloseable(UserId.KEY, userId)) {
			log.info("{} {} {} {}ms", exchange.getRequest().getMethod(), path, outcome,
					(System.nanoTime() - start) / 1_000_000);
		}
	}
}
