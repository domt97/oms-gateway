package com.dotran.oms.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.dotran.oms.gateway.session.TokenStore;

/** The shipped values, and what stops the startup. */
@SpringBootTest
class GatewayPropertiesTest {

	private static final String KEY = "dGVzdC1vbmx5LXRva2VuLWtleS0wMTIzNDU2Nzg5MCE=";
	private static final String LIMITER_KEY = "0123456789012345678901234567890123";

	@Autowired
	GatewayProperties shipped;

	@Test
	void limitsAndTimeouts() {
		assertThat(shipped.secureCookies()).isTrue();
		assertThat(shipped.signIn().perMinute()).isEqualTo(60);
		assertThat(shipped.signIn().refusalTime()).isEqualTo(Duration.ofMillis(1150));
		assertThat(shipped.signIn().storeDeadline()).isEqualTo(Duration.ofMillis(100));
		assertThat(shipped.session().idleTimeout()).isEqualTo(Duration.ofMinutes(30));
		assertThat(shipped.signUp().perHour()).isEqualTo(10);
		// auth-service's budgets (5 s, 4 s, 3 s, 6 s, 4 s, 12 s) + 2 s.
		assertThat(shipped.auth().signInTimeout()).isEqualTo(Duration.ofSeconds(7));
		assertThat(shipped.auth().refreshTimeout()).isEqualTo(Duration.ofSeconds(6));
		assertThat(shipped.auth().signOutTimeout()).isEqualTo(Duration.ofSeconds(5));
		assertThat(shipped.auth().signUpTimeout()).isEqualTo(Duration.ofSeconds(8));
		assertThat(shipped.auth().signOutEverywhereTimeout()).isEqualTo(Duration.ofSeconds(6));
		assertThat(shipped.auth().passwordTimeout()).isEqualTo(Duration.ofSeconds(14));
		// The lease covers the reads before the call (0.6 s), storing (2 s) and ending (1.7 s) a session after it.
		assertThat(TokenStore.PASSWORD_CHANGE).isGreaterThan(shipped.auth().passwordTimeout().plusMillis(4300));
	}

	@Test
	void weakSettingsStopTheStartupWithoutShowingThem() {
		assertThat(with(List.of("https://shop.example"), KEY, LIMITER_KEY, "s")).hasToString("GatewayProperties[redacted]");
		assertThatThrownBy(() -> with(List.of(), KEY, LIMITER_KEY, "s")).hasMessageContaining("allowed-origins");
		assertThatThrownBy(() -> with(List.of("*"), KEY, LIMITER_KEY, "s")).hasMessageContaining("allowed-origins");
		assertThatThrownBy(() -> with(List.of("https://a.b/"), KEY, LIMITER_KEY, "s")).hasMessageContaining("allowed-origins");
		assertThatThrownBy(() -> with(List.of("https://a.b"), "c2hvcnQ=", LIMITER_KEY, "s"))
				.hasMessageContaining("token-key").hasMessageNotContaining("c2hvcnQ=");
		assertThatThrownBy(() -> with(List.of("https://a.b"), KEY, "short", "s")).hasMessageContaining("limiter-key")
				.hasMessageNotContaining("short");
		assertThatThrownBy(() -> with(List.of("https://a.b"), KEY, LIMITER_KEY, " ")).hasMessageContaining("client-secret");
		assertThatThrownBy(() -> with(List.of("https://a.b"), KEY, LIMITER_KEY, "${OMS_GATEWAY_CLIENT_SECRET}"))
				.hasMessageContaining("client-secret");
	}

	private static GatewayProperties with(List<String> origins, String tokenKey, String limiterKey, String secret) {
		return new GatewayProperties(origins, true, 0, tokenKey, limiterKey, null, null, null, null,
				new GatewayProperties.ServiceToken(URI.create("http://x"), "oms-gateway", secret));
	}
}
