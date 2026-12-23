package com.dotran.oms.gateway.auth;

import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;

import com.dotran.oms.gateway.config.GatewayProperties;

import tools.jackson.databind.JsonNode;

/**
 * The gateway's own token for auth-service. Fetched only here, by the scheduler, before the held one ends: no request
 * ever waits for it. The instance is ready for traffic once it has held a first one.
 */
@Component("serviceToken")
public class ServiceTokenHolder implements HealthIndicator {

	private static final Logger log = LoggerFactory.getLogger(ServiceTokenHolder.class);
	private static final Duration RENEW_BEFORE = Duration.ofSeconds(30);
	private static final Duration TIMEOUT = Duration.ofSeconds(2);

	private record Held(String token, Instant expiresAt) {
		@Override
		public String toString() {
			return "Held[redacted]";
		}
	}

	private final WebClient client;
	private final GatewayProperties.ServiceToken settings;
	private volatile Held held;
	private volatile boolean refused;

	public ServiceTokenHolder(AuthClientConfig.Clients clients, GatewayProperties properties) {
		this.client = clients.serviceToken();
		this.settings = properties.serviceToken();
	}

	/** The token, or null when none is held: auth-service cannot be called then. */
	String token() {
		Held now = held;
		return now != null && now.expiresAt().isAfter(Instant.now()) ? now.token() : null;
	}

	/** auth-service refused the token: fetch another soon, and keep this one until then. */
	void refused() {
		refused = true;
	}

	@Scheduled(fixedDelay = 2000)
	void renew() {
		Held now = held;
		if (now == null || refused || now.expiresAt().isBefore(Instant.now().plus(RENEW_BEFORE))) {
			fetch();
		}
	}

	/** In the readiness group: down until the first token came, then always up (a later loss answers honest 503s). */
	@Override
	public Health health() {
		return (held == null ? Health.down() : Health.up()).build();
	}

	private void fetch() {
		Instant asked = Instant.now();
		try {
			JsonNode answer = client.post().uri(settings.uri()).contentType(MediaType.APPLICATION_FORM_URLENCODED)
					.body(BodyInserters.fromFormData("grant_type", "client_credentials")
							.with("client_id", settings.clientId()).with("client_secret", settings.clientSecret()))
					.retrieve().bodyToMono(JsonNode.class).block(TIMEOUT);
			String token = answer == null ? "" : answer.path("access_token").asString("");
			long seconds = answer == null ? 0 : answer.path("expires_in").asLong(0);
			if (token.isEmpty() || seconds <= 0) {
				log.error("Service token: the answer has no usable token");
				return;
			}
			held = new Held(token, asked.plusSeconds(seconds));
			refused = false;
		}
		catch (RuntimeException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			log.warn("Service token not fetched: held={} cause={}", token() != null, cause.getClass().getName());
		}
	}
}
