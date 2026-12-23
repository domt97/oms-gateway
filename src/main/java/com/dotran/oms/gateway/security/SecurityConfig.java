package com.dotran.oms.gateway.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.ReactiveAuthorizationManager;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authorization.AuthorizationContext;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository;
import org.springframework.security.web.server.firewall.ServerExchangeRejectedHandler;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;

import com.dotran.oms.gateway.config.GatewayProperties;
import com.dotran.oms.gateway.edge.ManagementPort;
import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;
import com.dotran.oms.gateway.session.SessionRelay;

/**
 * The edge's only chain, on both ports. Open: the anonymous storefront reads (business rule U8 of the staff sign-in
 * plan), sign-up and sign-in, and health and metrics on the management port. Everything else under {@code /v1} needs a
 * session, whose access token is then sent on. Every request that may change something passes the CSRF and Origin checks
 * first.
 *
 * <p>Spring Security's defaults are not used at the edge: they serve a login page, ask for HTTP Basic and keep a session
 * of their own.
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
	SecurityWebFilterChain edgeChain(ServerHttpSecurity http, ManagementPort managementPort, ErrorResponseWriter errors,
			SessionRelay relay, ServerCsrfTokenRepository csrfTokens, GatewayProperties properties) {
		ReactiveAuthorizationManager<AuthorizationContext> session = (user, context) -> relay
				.authenticate(context.getExchange()).map(AuthorizationDecision::new);
		return http
				.authorizeExchange(exchanges -> exchanges
						.matchers(onManagementPort(managementPort, "/actuator/health", "/actuator/health/**",
								"/actuator/metrics", "/actuator/metrics/**")).permitAll()
						// Nothing of the edge on the management port: the path guard does not run there.
						.matchers(exchange -> managementPort.received(exchange.getRequest())
								? ServerWebExchangeMatcher.MatchResult.match()
								: ServerWebExchangeMatcher.MatchResult.notMatch()).denyAll()
						.pathMatchers(HttpMethod.GET, ANONYMOUS_READS).permitAll()
						.pathMatchers("/auth/csrf", "/auth/sign-up", "/auth/login", "/auth/logout").permitAll()
						.pathMatchers("/auth/me", "/auth/password", "/auth/sign-out-everywhere", "/v1/**").access(session)
						.anyExchange().denyAll())
				.csrf(csrf -> csrf.csrfTokenRepository(csrfTokens)
						.csrfTokenRequestHandler(new CsrfSettings.HeaderOnly())
						.accessDeniedHandler((exchange, denied) -> CsrfSettings.refuse(exchange, errors)))
				.addFilterBefore(CsrfSettings.originCheck(properties.allowedOrigins(), errors),
						SecurityWebFiltersOrder.CSRF)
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
