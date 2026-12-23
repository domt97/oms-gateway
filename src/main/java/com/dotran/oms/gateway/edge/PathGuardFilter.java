package com.dotran.oms.gateway.edge;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;

import reactor.core.publisher.Mono;

/** Applies {@link PathGuard} before security and routing, on the application port only. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class PathGuardFilter implements WebFilter {

	private final ManagementPort managementPort;
	private final ErrorResponseWriter errors;

	public PathGuardFilter(ManagementPort managementPort, ErrorResponseWriter errors) {
		this.managementPort = managementPort;
		this.errors = errors;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		if (managementPort.received(exchange.getRequest())) {
			return chain.filter(exchange);
		}
		return switch (PathGuard.check(exchange.getRequest().getURI().getRawPath())) {
			case PASS -> chain.filter(exchange);
			case MALFORMED -> errors.write(exchange, HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, "Malformed path");
			case UNKNOWN -> errors.write(exchange, HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Not found");
		};
	}
}
