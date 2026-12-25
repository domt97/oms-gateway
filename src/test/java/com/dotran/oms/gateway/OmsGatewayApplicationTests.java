package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.gateway.actuate.GatewayControllerEndpoint;
import org.springframework.cloud.gateway.actuate.GatewayLegacyControllerEndpoint;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.WebsocketRoutingFilter;
import org.springframework.cloud.gateway.filter.headers.ForwardedHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.RemoveForwardedHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.RemoveXForwardedHeadersFilter;
import org.springframework.cloud.gateway.filter.headers.XForwardedHeadersFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;

/** The shipped configuration: ports and the edge settings of ADR 0009 "Gateway technology". */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class OmsGatewayApplicationTests {

	@Autowired
	Environment env;

	@Autowired
	ApplicationContext context;

	@Autowired
	RouteLocator locator;

	@Autowired
	HttpClientProperties client;

	@Test
	void configuredPorts() {
		assertThat(env.getProperty("server.port")).isEqualTo("8078");
		assertThat(env.getProperty("management.server.port")).isEqualTo("9078");
	}

	@Test
	void forwardedHeadersAreNeitherTrustedNorAdded() {
		assertThat(env.getProperty("server.forward-headers-strategy")).isEqualTo("none");
		assertThat(env.getProperty("spring.cloud.gateway.server.webflux.x-forwarded.enabled")).isEqualTo("false");
		assertThat(env.getProperty("spring.cloud.gateway.server.webflux.forwarded.enabled")).isEqualTo("false");
	}

	@Test
	void gatewayEndpointOffAndRedisOutOfHealth() {
		assertThat(env.getProperty("management.endpoint.gateway.access")).isEqualTo("none");
		assertThat(env.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,metrics");
		assertThat(env.getProperty("management.health.redis.enabled")).isEqualTo("false");
	}

	@Test
	void theSettingsTakeEffect() {
		// The beans behind the properties above, so a renamed property in a newer line fails here.
		// Spring Cloud Gateway adds Forwarded / X-Forwarded-* only with trusted proxies configured (never here); the
		// properties are a second guard. Its Remove*ForwardedHeadersFilter beans drop the client's copies outbound.
		assertThat(context.getBeanNamesForType(XForwardedHeadersFilter.class)).isEmpty();
		assertThat(context.getBeanNamesForType(ForwardedHeadersFilter.class)).isEmpty();
		assertThat(context.getBeanNamesForType(RemoveXForwardedHeadersFilter.class)).hasSize(1);
		assertThat(context.getBeanNamesForType(RemoveForwardedHeadersFilter.class)).hasSize(1);
		assertThat(context.containsBean("redisHealthContributor")).isFalse();
	}

	@Test
	void routesTimeoutsAndPool() {
		List<Route> routes = locator.getRoutes().collectList().block();
		assertThat(routes).extracting(Route::getId, route -> route.getUri().toString()).containsExactly(
				tuple("store-product-import", "http://localhost:8048"),
				tuple("store", "http://localhost:8048"),
				tuple("inventory", "http://localhost:8058"),
				tuple("order", "http://localhost:8068"),
				tuple("customer", "http://localhost:8098"),
				tuple("cart", "http://localhost:8108"));
		assertThat(routes.get(0).getMetadata()).containsEntry("response-timeout", "70000");
		assertThat(client.getResponseTimeout()).isEqualTo(Duration.ofSeconds(20));
		assertThat(client.getConnectTimeout()).isEqualTo(1000);
		// Only a FIXED pool obeys acquire-timeout.
		assertThat(client.getPool().getType()).isEqualTo(HttpClientProperties.Pool.PoolType.FIXED);
		assertThat(client.getPool().getAcquireTimeout()).isEqualTo(1000);
		assertThat(client.getPool().getMaxIdleTime()).isLessThan(Duration.ofSeconds(60));
		assertThat(env.getProperty("oms.gateway.stalled-response-timeout", Duration.class))
				.isGreaterThan(Duration.ofMillis(70000));
	}

	@Test
	void websocketsAreNotProxied() {
		assertThat(context.getBeanNamesForType(WebsocketRoutingFilter.class)).isEmpty();
	}

	/** Even exposed by mistake, the gateway endpoint does not exist: {@code access: none}. */
	@Nested
	@SpringBootTest(properties = "management.endpoints.web.exposure.include=health,gateway")
	class GatewayEndpointExposedByMistake {

		@Autowired
		ApplicationContext exposedContext;

		@Test
		void gatewayEndpointStillAbsent() {
			assertThat(exposedContext.getBeanNamesForType(GatewayControllerEndpoint.class)).isEmpty();
			assertThat(exposedContext.getBeanNamesForType(GatewayLegacyControllerEndpoint.class)).isEmpty();
		}
	}

	@Test
	void noGeneratedUserPasswordIsLogged(CapturedOutput output) {
		// Spring Boot logs a generated password when it creates its default user; the gateway has no user store.
		assertThat(output.getAll()).doesNotContainIgnoringCase("generated security password");
	}
}
