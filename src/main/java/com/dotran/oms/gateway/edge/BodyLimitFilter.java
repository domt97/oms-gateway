package com.dotran.oms.gateway.edge;

import java.util.concurrent.atomic.AtomicLong;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.server.PathContainer.PathSegment;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.dotran.oms.gateway.error.ClientGone;
import com.dotran.oms.gateway.error.PayloadTooLargeException;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * At most {@value #MAX_BODY} bytes of request body, {@value #MAX_AUTH_BODY} for the gateway's own {@code /auth} handlers. A larger {@code Content-Length} is refused before a byte is read or
 * forwarded; a chunked body is counted as it streams, and passing the limit cancels the call to the service, which has
 * then seen a truncated body only.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class BodyLimitFilter implements WebFilter {

	static final int MAX_BODY = 1024 * 1024;
	static final int MAX_AUTH_BODY = 4096;

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		// Decoded, as the path guard and the handlers see it. Everything but a proxied path gets the small limit.
		boolean proxied = exchange.getRequest().getPath().pathWithinApplication().elements().size() > 1
				&& "v1".equals(firstSegment(exchange));
		int limit = proxied ? MAX_BODY : MAX_AUTH_BODY;
		if (exchange.getRequest().getHeaders().getContentLength() > limit) {
			return Mono.error(PayloadTooLargeException.on(exchange));
		}
		ServerHttpRequest limited = new ServerHttpRequestDecorator(exchange.getRequest()) {
			@Override
			public Flux<DataBuffer> getBody() {
				AtomicLong seen = new AtomicLong();
				return super.getBody().doOnError(error -> ClientGone.markIfDisconnected(exchange, error)).handle((buffer, sink) -> {
					if (seen.addAndGet(buffer.readableByteCount()) > limit) {
						DataBufferUtils.release(buffer);
						sink.error(PayloadTooLargeException.on(exchange));
						return;
					}
					sink.next(buffer);
				});
			}
		};
		return chain.filter(exchange.mutate().request(limited).build());
	}

	private static String firstSegment(ServerWebExchange exchange) {
		return exchange.getRequest().getPath().pathWithinApplication().elements().get(1) instanceof PathSegment first
				? first.valueToMatch() : "";
	}
}
