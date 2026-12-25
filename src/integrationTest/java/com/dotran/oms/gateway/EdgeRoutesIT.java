package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.dotran.oms.gateway.support.EdgeIT;
import com.dotran.oms.gateway.support.StubService;

/** The shipped rules: what reaches a service, with which headers, and what the browser gets back. */
class EdgeRoutesIT extends EdgeIT {

	@ParameterizedTest
	@CsvSource({"/v1/store/merchants/m1/stores/s1, stores",
			"/v1/store/merchants/m1/stores/s1/products/search?name=caf%C3%A9+%26&page=0, stores",
			"/v1/store/merchants/m1/stores/s1/products/p%201, stores",
			"/v1/inventory/inventories/products/p1, inventory"})
	void anonymousReadsReachTheirServiceUnchanged(String path, String service) throws Exception {
		HttpResponse<String> response = send(request(path).GET());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualTo(service);
		StubService stub = service.equals("stores") ? STORES : INVENTORY;
		assertThat(stub.received()).singleElement().satisfies(got -> assertThat(got.uri()).isEqualTo(path));
	}

	@ParameterizedTest
	@CsvSource({"GET, /v1/store/me/memberships", "GET, /v1/store/merchants/m1", "GET, /v1/store/merchants/m1/stores",
			"GET, /v1/store/merchants/m1/stores/s1/collections",
			"HEAD, /v1/store/merchants/m1/stores/s1", "OPTIONS, /v1/store/merchants/m1/stores/s1",
			"POST, /v1/store/merchants", "PUT, /v1/store/merchants/m1/stores/s1/close",
			"POST, /v1/store/merchants/m1/stores/s1/products/import", "DELETE, /v1/store/merchants/m1/stores/s1",
			"GET, /v1/inventory/inventories/i1", "POST, /v1/inventory/inventories/i1",
			"GET, /v1/order/merchants/m1/stores/s1/orders", "POST, /v1/order/merchants/m1/stores/s1/orders/o1/accept",
			"GET, /v1/customer/me", "PUT, /v1/customer/me", "DELETE, /v1/customer/me",
			"GET, /v1/cart/me", "GET, /v1/cart/me/summary", "POST, /v1/cart/me/lines", "PUT, /v1/cart/me/lines/l1",
			"DELETE, /v1/cart/me/lines/l1", "POST, /v1/cart/me/clear"})
	void everythingElseNeedsASession(String method, String path) throws Exception {
		HttpResponse<String> response = send(request(path).header("Authorization", "Bearer forged")
				.header("Origin", "http://localhost:5173").header("Cookie", "XSRF-TOKEN=t").header("X-XSRF-TOKEN", "t")
				.method(method, HttpRequest.BodyPublishers.noBody()));

		assertThat(response.statusCode()).isEqualTo(401);
		if (!method.equals("HEAD")) {
			assertError(response, 401, "UNAUTHENTICATED");
		}
		assertNoServiceCalled();
	}

	@ParameterizedTest
	@ValueSource(strings = {"/internal/v1/store/x", "/actuator/health", "/actuator/metrics", "/auth/signup",
			"/v1/store/admin/merchants/m1/owner", "/v1/customer/admin/x", "/v1/customer", "/v1/cart/admin/x", "/v1/cart",
			"/v1/store/%61dmin/x", "/v1/other/x", "/",
			"/v1/store/merchants/m1/stores/"})
	void whatTheEdgeDoesNotKnowIs404(String path) throws Exception {
		assertError(send(request(path).GET()), 404, "NOT_FOUND");
		assertNoServiceCalled();
	}

	@ParameterizedTest
	@ValueSource(strings = {"/v1/store/merchants/m1/stores/..", "/v1/store/merchants/m1/stores/%2e%2e",
			"/v1/store/merchants/m1/stores/a%2fb", "/v1/store/merchants/m1/stores/s1;x=y", "//v1/store/x",
			"/v1/store/merchants/m1/stores/a%00", "/v1/store/merchants/m1/stores/a%c0%af"})
	void ambiguousPathsAreRefused(String path) throws Exception {
		String answer = raw("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");

		assertThat(answer).startsWith("HTTP/1.1 400 ").contains("\"code\":\"BAD_REQUEST\"", "X-Request-Id: ");
		assertNoServiceCalled();
	}

	/** Not a URI at all: Spring's server adapter answers before any filter, so without a body. */
	@ParameterizedTest
	@ValueSource(strings = {"/v1/store/merchants/m1/stores/a\\b", "/v1/store/merchants/m1/stores/a%zz"})
	void whatIsNoUriIsRefusedWithAnEmpty400(String path) throws Exception {
		String answer = raw("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");

		assertThat(answer).startsWith("HTTP/1.1 400 ").endsWith("\r\n\r\n");
		assertNoServiceCalled();
	}

	@Test
	void aMethodSpringSecuritysFirewallRefusesIs400() throws Exception {
		assertError(send(request(STORE_READ).method("TRACK", HttpRequest.BodyPublishers.noBody())), 400, "BAD_REQUEST");
		assertNoServiceCalled();
	}

	@Test
	void theBrowsersCredentialsAndForwardingHeadersStayAtTheEdge() throws Exception {
		send(request(STORE_READ).header("Cookie", "OMS_SESSION=s").header("Authorization", "Bearer t")
				.header("X-XSRF-TOKEN", "x").header("Forwarded", "for=1.2.3.4").header("X-Forwarded-For", "1.2.3.4")
				.header("X-Forwarded-Host", "evil").header("X-Real-IP", "1.2.3.4").header("X-Oms-Client-Ip", "1.2.3.4")
				.header("Accept-Language", "vi").GET());

		assertThat(STORES.received()).singleElement().satisfies(got -> {
			assertThat(got.headers().keySet()).noneMatch(name -> name.toLowerCase()
					.matches("cookie|authorization|x-xsrf-token|forwarded|x-forwarded-.*|x-real-ip|x-oms-.*"));
			assertThat(got.headers().getFirst("Accept-Language")).isEqualTo("vi");
			assertThat(got.headers().getFirst("Host")).isEqualTo(URI.create(STORES.url()).getAuthority());
		});
	}

	@Test
	void theServicesCookieChallengeAndRequestIdStayBehindTheEdge() throws Exception {
		STORES.answerWith(exchange -> {
			exchange.getResponseHeaders().add("Set-Cookie", "JSESSIONID=x");
			exchange.getResponseHeaders().add("WWW-Authenticate", "Bearer");
			exchange.getResponseHeaders().add("X-Request-Id", "from-service");
			exchange.getResponseHeaders().add("X-Kept", "yes");
			StubService.answer(exchange, 404, "{\"code\":\"X\"}");
		});

		HttpResponse<String> response = send(request(STORE_READ).header("X-Request-Id", "web-1").GET());

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.body()).isEqualTo("{\"code\":\"X\"}");
		assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
		assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
		assertThat(response.headers().firstValue("X-Kept")).hasValue("yes");
		assertThat(response.headers().allValues("X-Request-Id")).containsExactly("web-1");
		assertThat(STORES.received().get(0).headers().get("X-Request-Id")).containsExactly("web-1");
	}

	@Test
	void aMalformedRequestIdIsReplacedOnBothSides() throws Exception {
		HttpResponse<String> response = send(request(STORE_READ).header("X-Request-Id", "no spaces allowed").GET());

		String id = response.headers().firstValue("X-Request-Id").orElseThrow();
		assertThat(id).matches("[0-9a-f-]{36}");
		assertThat(STORES.received().get(0).headers().get("X-Request-Id")).containsExactly(id);
	}

	@Test
	void theRequestIdCannotBeRemovedThroughTheConnectionHeader() throws Exception {
		raw("GET " + STORE_READ + " HTTP/1.1\r\nHost: localhost\r\nX-Request-Id: web-2\r\n"
				+ "Connection: close, X-Request-Id\r\n\r\n");

		assertThat(STORES.received().get(0).headers().get("X-Request-Id")).containsExactly("web-2");
	}

	@Test
	void anUpgradeToWebsocketIsAnOrdinaryRequest() throws Exception {
		String answer = raw("GET " + STORE_READ + " HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade, close\r\n"
				+ "Upgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGVzdHRlc3R0ZXN0dGVzdA==\r\n\r\n");

		assertThat(answer).startsWith("HTTP/1.1 200 ");
		assertThat(STORES.received().get(0).headers().getFirst("Upgrade")).isNull();
	}

	@Test
	void aServiceTooSlowToAnswerIs504() throws Exception {
		STORES.answerWith(exchange -> {
			StubService.pause(3000);
			StubService.answer(exchange, 200, "late");
		});

		assertError(send(request(STORE_READ).GET()), 504, "GATEWAY_TIMEOUT");
	}

	@Test
	void aServiceThatClosesWithoutAnsweringIs503() throws Exception {
		STORES.answerWith(com.sun.net.httpserver.HttpExchange::close);

		HttpResponse<String> response = send(request(STORE_READ).GET());

		assertError(response, 503, "SERVICE_UNAVAILABLE");
		assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
	}

	@Test
	void aServiceThatStallsInTheMiddleOfItsAnswerIsCutOff() throws Exception {
		STORES.answerWith(exchange -> {
			exchange.sendResponseHeaders(200, 100);
			exchange.getResponseBody().write("half".getBytes());
			exchange.getResponseBody().flush();
			StubService.pause(9000);
			exchange.close();
		});
		long start = System.nanoTime();

		// Broken, not a short answer that looks complete.
		assertThatThrownBy(() -> send(request(STORE_READ).GET())).isInstanceOf(IOException.class);
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
	}

	@Test
	void aHungServiceUsesUpOnlyItsOwnConnections() throws Exception {
		STORES.answerWith(exchange -> {
			exchange.sendResponseHeaders(200, 4);
			exchange.getResponseBody().flush();
			StubService.pause(3000);
			exchange.getResponseBody().write("done".getBytes());
			exchange.close();
		});
		List<CompletableFuture<HttpResponse<String>>> holding = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			holding.add(http.sendAsync(request(STORE_READ).GET().build(), HttpResponse.BodyHandlers.ofString()));
		}
		StubService.pause(300);

		assertThat(send(request("/v1/inventory/inventories/products/p1").GET()).statusCode()).isEqualTo(200);
		assertError(send(request(STORE_READ).GET()), 503, "SERVICE_UNAVAILABLE");
		for (CompletableFuture<HttpResponse<String>> held : holding) {
			assertThat(held.get().body()).isEqualTo("done");
		}
	}

	@Test
	void theManagementPortServesHealthAndMetricsOnly() throws Exception {
		assertThat(management("/actuator/health/liveness").statusCode()).isEqualTo(200);
		assertThat(management("/actuator/metrics").statusCode()).isEqualTo(200);
		assertThat(management("/actuator/env").statusCode()).isEqualTo(401);
		assertThat(management("/actuator/gateway/routes").statusCode()).isEqualTo(401);
		assertThat(management("/v1/store/me/memberships").statusCode()).isEqualTo(401);
	}

	private HttpResponse<String> management(String path) throws Exception {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).GET());
	}

	private static void assertNoServiceCalled() {
		assertThat(STORES.received()).isEmpty();
		assertThat(INVENTORY.received()).isEmpty();
		assertThat(ORDERS.received()).isEmpty();
		assertThat(CUSTOMERS.received()).isEmpty();
		assertThat(CARTS.received()).isEmpty();
	}

	/** Redis has never been there (port 1): no request waits for a connection, and none is taken for signed out. */
	@Test
	void withoutRedisASessionIsUnknownNotEnded() throws Exception {
		long start = System.nanoTime();
		HttpResponse<String> response = send(request("/v1/store/me/memberships")
				.header("Cookie", "OMS_SESSION=11111111-2222-3333-4444-555555555555").GET());
		assertThat(System.nanoTime() - start).isLessThan(400_000_000L);
		assertError(response, 503, "AUTH_UNAVAILABLE");
		assertNoServiceCalled();
	}
}
