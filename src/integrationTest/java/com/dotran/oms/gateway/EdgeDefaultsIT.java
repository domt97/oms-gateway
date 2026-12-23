package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The real server on its fixed ports (8078, management 9078): the edge refuses every path without a session, and
 * never offers a login page, HTTP Basic or Spring Cloud Gateway's actuator endpoint.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class EdgeDefaultsIT {

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(2))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();

	private HttpResponse<String> get(int port, String path, String accept) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.timeout(Duration.ofSeconds(5))
				.header("Accept", accept)
				.GET()
				.build();
		return http.send(request, HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void everyApplicationPathIsRefusedWithoutChallenge() throws Exception {
		for (String path : new String[] {"/", "/v1/store/x", "/login", "/logout", "/oauth2/authorization/x",
				"/actuator/health"}) {
			for (String accept : new String[] {"application/json", "text/html"}) {
				HttpResponse<String> response = get(8078, path, accept);
				assertThat(response.statusCode()).as("%s %s", path, accept).isIn(401, 404);
				assertThat(response.headers().firstValue("WWW-Authenticate")).as(path).isEmpty();
				assertThat(response.headers().firstValue("Location")).as(path).isEmpty();
				assertThat(response.body()).as(path).doesNotContainIgnoringCase("<form");
			}
		}
	}

	@Test
	void managementPortServesHealthAndMetricsOnly() throws Exception {
		assertThat(get(9078, "/actuator/health/liveness", "application/json").statusCode()).isEqualTo(200);
		assertThat(get(9078, "/actuator/metrics", "application/json").statusCode()).isEqualTo(200);
		// Not ready without the first service token (the test's identity provider does not exist).
		assertThat(get(9078, "/actuator/health/readiness", "application/json").statusCode()).isEqualTo(503);
		// SecurityConfig's chain also covers the management port: anything but health and metrics is refused (401, not 404).
		for (String path : new String[] {"/actuator", "/actuator/gateway/routes", "/actuator/env", "/nothing"}) {
			assertThat(get(9078, path, "application/json").statusCode()).as(path).isEqualTo(401);
		}
	}
}
