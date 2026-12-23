package com.dotran.oms.gateway.security;

import java.util.List;
import java.util.Set;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;

import com.dotran.oms.gateway.config.GatewayProperties;
import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;

import reactor.core.publisher.Mono;

/**
 * Two checks on every request that may change something, before the session is read: the header {@code X-XSRF-TOKEN}
 * equals the cookie {@code XSRF-TOKEN}, and {@code Origin} is one of ours.
 */
@Configuration
class CsrfSettings {

	private static final Set<HttpMethod> SAFE = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS,
			HttpMethod.TRACE);

	/** Read by oms-web's script, so not HttpOnly. */
	@Bean
	ServerCsrfTokenRepository csrfTokens(GatewayProperties properties) {
		CookieServerCsrfTokenRepository cookies = CookieServerCsrfTokenRepository.withHttpOnlyFalse();
		cookies.setCookiePath("/");
		cookies.setCookieCustomizer(cookie -> cookie.secure(properties.secureCookies()).sameSite("Lax"));
		return cookies;
	}

	/** Takes the token from the header only. Spring's own also reads form bodies, which would then be missing upstream. */
	static class HeaderOnly extends ServerCsrfTokenRequestAttributeHandler {
		@Override
		public Mono<String> resolveCsrfTokenValue(ServerWebExchange exchange, CsrfToken token) {
			return Mono.justOrEmpty(exchange.getRequest().getHeaders().getFirst(token.getHeaderName()));
		}
	}

	static WebFilter originCheck(List<String> allowed, ErrorResponseWriter errors) {
		Set<String> origins = Set.copyOf(allowed);
		return (exchange, chain) -> {
			List<String> sent = exchange.getRequest().getHeaders().getOrEmpty(HttpHeaders.ORIGIN);
			boolean passes = SAFE.contains(exchange.getRequest().getMethod())
					|| sent.size() == 1 && sent.get(0) != null && origins.contains(sent.get(0));
			return passes ? chain.filter(exchange) : refuse(exchange, errors);
		};
	}

	static Mono<Void> refuse(ServerWebExchange exchange, ErrorResponseWriter errors) {
		return errors.write(exchange, HttpStatus.FORBIDDEN, ErrorCode.CSRF_INVALID, "Invalid CSRF token or origin");
	}
}
