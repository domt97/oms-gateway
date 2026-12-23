package com.dotran.oms.gateway.auth;

import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/** The clients towards auth-service and the identity provider's token endpoint. */
@Configuration
public class AuthClientConfig {

	/** Each kind of call has connections of its own: many slow sign-ins or sign-ups never keep a refresh waiting. */
	record Clients(WebClient signIn, WebClient signUp, WebClient account, WebClient session, WebClient serviceToken) {
	}

	@Bean
	Clients authClients() {
		return new Clients(client("auth-sign-in", 200), client("auth-sign-up", 100), client("auth-account", 100),
				client("auth-session", 200), client("service-token", 2));
	}

	/** As auth-service's own towards the identity provider: opens at 50 % failures of the last 20 calls, for 10 s. */
	@Bean
	CircuitBreakerRegistry authBreakers(MeterRegistry metrics) {
		CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom().slidingWindowSize(20)
				.minimumNumberOfCalls(10).failureRateThreshold(50).waitDurationInOpenState(Duration.ofSeconds(10))
				.permittedNumberOfCallsInHalfOpenState(3).build());
		TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(metrics);
		return breakers;
	}

	private static WebClient client(String name, int connections) {
		HttpClient http = HttpClient.create(ConnectionProvider.builder(name).maxConnections(connections)
				.pendingAcquireTimeout(Duration.ofSeconds(1)).maxIdleTime(Duration.ofSeconds(30)).build())
				.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
				// Reactor Netty sends a request again when a kept connection turns out closed: never here.
				.disableRetry(true);
		return WebClient.builder().clientConnector(new ReactorClientHttpConnector(http))
				.codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(64 * 1024)).build();
	}
}
