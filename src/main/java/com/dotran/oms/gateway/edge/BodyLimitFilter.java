package com.dotran.oms.gateway.edge;

import java.util.concurrent.atomic.AtomicLong;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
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
 * At most {@value #MAX_BODY} bytes of request body. A larger {@code Content-Length} is refused before a byte is read or
 * forwarded; a chunked body is counted as it streams, and passing the limit cancels the call to the service, which has
 * then seen a truncated body only.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class BodyLimitFilter implements WebFilter {

	static final int MAX_BODY = 1024 * 1024;

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		if (exchange.getRequest().getHeaders().getContentLength() > MAX_BODY) {
			return Mono.error(PayloadTooLargeException.on(exchange));
		}
		ServerHttpRequest limited = new ServerHttpRequestDecorator(exchange.getRequest()) {
			@Override
			public Flux<DataBuffer> getBody() {
				AtomicLong seen = new AtomicLong();
				return super.getBody().doOnError(error -> ClientGone.markIfDisconnected(exchange, error)).handle((buffer, sink) -> {
					if (seen.addAndGet(buffer.readableByteCount()) > MAX_BODY) {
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
}
