package com.dotran.oms.gateway.logging;

import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.dotran.oms.gateway.session.SessionRelay;

import io.micrometer.context.ThreadLocalAccessor;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/** The signed-in user on every log line, once the session is known (BR-USR-07: the id, never a name). */
public class UserId implements ThreadLocalAccessor<String> {

	/** Key in the MDC and in the Reactor context. */
	public static final String KEY = "userId";

	/** The request's user, or null. */
	public static String of(ServerWebExchange exchange) {
		SessionRelay.Access access = SessionRelay.of(exchange);
		return access == null ? null : access.session().userId();
	}

	public static Context in(Context context, ServerWebExchange exchange) {
		String userId = of(exchange);
		return userId == null ? context : context.put(KEY, userId);
	}

	@Override
	public Object key() {
		return KEY;
	}

	@Override
	public String getValue() {
		return MDC.get(KEY);
	}

	@Override
	public void setValue(String value) {
		MDC.put(KEY, value);
	}

	@Override
	public void setValue() {
		MDC.remove(KEY);
	}

	/** Right after Spring Security (-100), which has read the session by then. */
	@Component
	@Order(-90)
	static class Filter implements WebFilter {
		@Override
		public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
			return chain.filter(exchange).contextWrite(context -> in(context, exchange));
		}
	}
}
