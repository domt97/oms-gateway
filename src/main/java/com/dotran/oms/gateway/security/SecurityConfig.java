package com.dotran.oms.gateway.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.firewall.ServerExchangeRejectedHandler;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;

import com.dotran.oms.gateway.edge.ManagementPort;
import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;

/**
 * The edge's only chain, on both ports. Open: the anonymous storefront reads (business rule U8 of the staff sign-in
 * plan), and health and metrics on the management port. Everything else needs a session, which does not exist yet, so
 * it answers 401.
 *
 * <p>Spring Security's defaults are not used at the edge: they serve a login page, ask for HTTP Basic and, once a
 * client registration exists, switch to OAuth2 login. CSRF comes with the session: until then no request that changes
 * anything passes this chain.
 */
@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

	/** Read by shoppers who are not signed in: exactly these GETs, never with a token. */
	static final String[] ANONYMOUS_READS = {
			"/v1/store/merchants/*/stores/*",
			"/v1/store/merchants/*/stores/*/products/search",
			"/v1/store/merchants/*/stores/*/products/*",
			"/v1/inventory/inventories/products/*"
	};

	@Bean
	SecurityWebFilterChain edgeChain(ServerHttpSecurity http, ManagementPort managementPort,
			ErrorResponseWriter errors) {
		return http
				.authorizeExchange(exchanges -> exchanges
						.matchers(onManagementPort(managementPort, "/actuator/health", "/actuator/health/**",
								"/actuator/metrics", "/actuator/metrics/**")).permitAll()
						.pathMatchers(HttpMethod.GET, ANONYMOUS_READS).permitAll()
						.anyExchange().denyAll())
				.csrf(ServerHttpSecurity.CsrfSpec::disable)
				.httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
				.formLogin(ServerHttpSecurity.FormLoginSpec::disable)
				.logout(ServerHttpSecurity.LogoutSpec::disable)
				.requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
				.securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
				.exceptionHandling(denials -> denials
						.authenticationEntryPoint((exchange, denied) -> errors.write(exchange, HttpStatus.UNAUTHORIZED,
								ErrorCode.UNAUTHENTICATED, "Authentication required"))
						.accessDeniedHandler((exchange, denied) -> errors.write(exchange, HttpStatus.FORBIDDEN,
								ErrorCode.FORBIDDEN, "Access denied")))
				.build();
	}

	/** What Spring Security's own firewall refuses (a method or header it does not accept). */
	@Bean
	ServerExchangeRejectedHandler rejectedRequests(ErrorResponseWriter errors) {
		return (exchange, rejected) -> errors.write(exchange, HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST,
				"Bad request");
	}

	private static ServerWebExchangeMatcher onManagementPort(ManagementPort managementPort, String... paths) {
		ServerWebExchangeMatcher path = ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, paths);
		return exchange -> managementPort.received(exchange.getRequest()) ? path.matches(exchange)
				: ServerWebExchangeMatcher.MatchResult.notMatch();
	}
}
