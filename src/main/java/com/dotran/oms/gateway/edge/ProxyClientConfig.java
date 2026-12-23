package com.dotran.oms.gateway.edge;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The client of the proxied routes, beyond what {@code spring.cloud.gateway...httpclient} can set. */
@Configuration
public class ProxyClientConfig {

	/**
	 * The longest time without a byte read from a service, because it is silent or because the browser has stopped
	 * reading. A browser that keeps reading slowly is not bounded (open question 75). Spring Cloud Gateway's {@code response-timeout} ends
	 * with the response headers: without this, a service that stalls in the middle of a body holds its pooled
	 * connection for as long as the browser waits. Must stay above every route's response timeout.
	 */
	@Bean
	HttpClientCustomizer stalledResponseTimeout(@Value("${oms.gateway.stalled-response-timeout}") Duration timeout) {
		return client -> client.responseTimeout(timeout);
	}
}
