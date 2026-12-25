package com.dotran.oms.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The real server in front of five stub services, with short timeouts and two connections per service. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"management.server.port=0", "GATEWAY_RESPONSE_TIMEOUT=2s", "GATEWAY_IMPORT_TIMEOUT_MS=4000",
		"GATEWAY_STALLED_RESPONSE_TIMEOUT=5s", "GATEWAY_MAX_CONNECTIONS=2"})
public abstract class EdgeIT {

	protected static final String STORE_READ = "/v1/store/merchants/m1/stores/s1";

	protected static final StubService STORES = new StubService("stores");
	protected static final StubService INVENTORY = new StubService("inventory");
	protected static final StubService ORDERS = new StubService("orders");
	protected static final StubService CUSTOMERS = new StubService("customers");
	protected static final StubService CARTS = new StubService("carts");

	protected final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();

	@LocalServerPort
	protected int port;

	@LocalManagementPort
	protected int managementPort;

	@DynamicPropertySource
	static void services(DynamicPropertyRegistry registry) {
		registry.add("STORES_SERVICE_URL", STORES::url);
		registry.add("INVENTORY_SERVICE_URL", INVENTORY::url);
		registry.add("ORDER_SERVICE_URL", ORDERS::url);
		registry.add("CUSTOMER_SERVICE_URL", CUSTOMERS::url);
		registry.add("CART_SERVICE_URL", CARTS::url);
	}

	@BeforeEach
	void resetStubs() {
		STORES.reset();
		INVENTORY.reset();
		ORDERS.reset();
		CUSTOMERS.reset();
		CARTS.reset();
		BlockingCalls.drain();
	}

	@AfterEach
	void nothingBlockedANettyThread() {
		assertThat(BlockingCalls.describe()).isEmpty();
	}

	protected HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15));
	}

	protected HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	/** The bytes as given, for what no HTTP client sends; the whole answer, read until the server closes. */
	protected String raw(String request) throws IOException {
		try (Socket socket = new Socket("localhost", port)) {
			socket.setSoTimeout(10_000);
			socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
			socket.getOutputStream().flush();
			return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/** Sends the bytes, waits, then resets the connection, as a browser that goes away. */
	protected void sendAndReset(String request, long waitMillis) throws IOException {
		try (Socket socket = new Socket("localhost", port)) {
			socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
			socket.getOutputStream().flush();
			StubService.pause(waitMillis);
			socket.setSoLinger(true, 0);
		}
	}

	protected static void assertError(HttpResponse<String> response, int status, String code) {
		assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
		assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
		assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
		assertThat(response.headers().allValues("X-Request-Id")).hasSize(1);
		assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
		assertThat(response.body()).contains("\"status\":" + status, "\"code\":\"" + code + "\"", "\"errors\":null",
				"\"path\":\"" + response.uri().getRawPath() + "\"");
	}
}
