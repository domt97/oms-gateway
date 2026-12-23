package com.dotran.oms.gateway.edge;

import java.util.Locale;
import java.util.Set;

import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.session.SessionRelay;

/**
 * What a service receives: never the browser's cookies, credentials, forwarding headers or any {@code X-Oms-*} header,
 * always the gateway's request id, and the session's access token when SecurityConfig asked for a session. Works on the outbound copy only: the incoming request keeps its headers, from which
 * the client address is resolved. Runs after Spring Cloud Gateway's hop-by-hop filter, so a client cannot have the
 * request id removed by naming it in {@code Connection}.
 */
@Component
public class OutboundRequestHeaders implements HttpHeadersFilter, Ordered {

	private static final Set<String> STRIPPED = Set.of("cookie", "authorization", "x-xsrf-token", "forwarded",
			"x-real-ip");

	@Override
	public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
		HttpHeaders out = new HttpHeaders();
		input.forEach((name, values) -> {
			String lower = name.toLowerCase(Locale.ROOT);
			if (!STRIPPED.contains(lower) && !lower.startsWith("x-forwarded-") && !lower.startsWith("x-oms-")) {
				out.addAll(name, values);
			}
		});
		out.set(RequestId.HEADER, RequestId.of(exchange));
		SessionRelay.Access access = SessionRelay.of(exchange);
		if (access != null) {
			out.setBearerAuth(access.accessToken());
		}
		return out;
	}

	@Override
	public boolean supports(Type type) {
		return type == Type.REQUEST;
	}

	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE;
	}
}
