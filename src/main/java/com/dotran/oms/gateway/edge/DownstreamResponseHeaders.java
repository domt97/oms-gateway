package com.dotran.oms.gateway.edge;

import java.util.Locale;
import java.util.Set;

import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

/**
 * What the browser never gets from a service: a cookie (only the gateway owns cookies), an authentication challenge
 * (no Bearer or Basic at the edge), and the service's echo of the request id, which the gateway already set.
 */
@Component
public class DownstreamResponseHeaders implements HttpHeadersFilter, Ordered {

	private static final Set<String> STRIPPED = Set.of("set-cookie", "www-authenticate", "x-request-id");

	@Override
	public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
		HttpHeaders out = new HttpHeaders();
		input.forEach((name, values) -> {
			if (!STRIPPED.contains(name.toLowerCase(Locale.ROOT))) {
				out.addAll(name, values);
			}
		});
		return out;
	}

	@Override
	public boolean supports(Type type) {
		return type == Type.RESPONSE;
	}

	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE;
	}
}
