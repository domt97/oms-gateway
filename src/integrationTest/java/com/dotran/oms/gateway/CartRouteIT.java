package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/**
 * The customer's cart (ADR 0011): only with a session, whose token names the customer, and what the customer buys in no
 * log line, with the root logger at TRACE.
 */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {"logging.level.root=TRACE", "logging.level.com.sun.net.httpserver=INFO",
		"logging.level.org.testcontainers=INFO", "logging.level.com.github.dockerjava=INFO", "logging.level.tc=INFO"})
class CartRouteIT extends SessionIT {

	private static final String CART = "/v1/cart/me";
	private static final String LINES = CART + "/lines";
	private static final String LINE = LINES + "/0b0f7c1e-1111-4222-8333-444455556666";
	private static final String KEY = "7d9f2b64-5555-4666-8777-888899990000";
	private static final String ADD = "{\"merchantId\":\"m1\",\"storeId\":\"s1\",\"productId\":\"p1\","
			+ "\"sku\":\"ZEBEDEE-SKU-1\",\"quantity\":2}";

	/** Every write names the user of the page. */
	private HttpRequest.Builder write(String path, String body, String session) {
		return post(path, body, session).header("X-Expected-User", USER);
	}

	private HttpRequest.Builder add(String session) {
		return write(LINES, ADD, session).header("Idempotency-Key", KEY);
	}

	private List<HttpRequest.Builder> writes(String session) {
		return List.of(add(session), write(LINE, "", session).PUT(BodyPublishers.ofString("{\"quantity\":3}")),
				write(LINE, "", session).DELETE(), write(CART + "/clear", "{\"cartId\":\"c1\",\"version\":4}", session));
	}

	@Test
	void aSignedInCustomersCallsReachOnlyCartServiceWithTheSessionsToken() throws Exception {
		String session = signIn();
		CARTS.answerWith(exchange -> {
			exchange.getResponseHeaders().set("Cache-Control", "no-store");
			StubService.answer(exchange, 200, "carts");
		});

		HttpResponse<String> read = get(CART, session);
		assertThat(read.body()).isEqualTo("carts");
		assertThat(read.headers().allValues("Cache-Control")).containsExactly("no-store");
		assertThat(get(CART + "/summary", session).statusCode()).isEqualTo(200);
		for (HttpRequest.Builder write : writes(session)) {
			assertThat(send(write).statusCode()).isEqualTo(200);
		}

		assertThat(CARTS.received()).extracting(got -> got.method() + " " + got.uri() + " " + got.body()).containsExactly(
				"GET " + CART + " ", "GET " + CART + "/summary ", "POST " + LINES + " " + ADD,
				"PUT " + LINE + " {\"quantity\":3}", "DELETE " + LINE + " ",
				"POST " + CART + "/clear {\"cartId\":\"c1\",\"version\":4}");
		assertThat(CARTS.received()).allSatisfy(got -> {
			assertThat(sentToken(got)).startsWith("Bearer s3cret-access-");
			assertThat(got.headers().keySet()).noneMatch(name -> name.equalsIgnoreCase("cookie"));
		});
		assertThat(CARTS.received().subList(2, 6))
				.allSatisfy(got -> assertThat(got.headers().get("X-Expected-User")).containsExactly(USER));
		assertThat(CARTS.received().get(2).headers().get("Idempotency-Key")).containsExactly(KEY);
		assertThat(STORES.received()).isEmpty();
		assertThat(INVENTORY.received()).isEmpty();
		assertThat(ORDERS.received()).isEmpty();
		assertThat(CUSTOMERS.received()).isEmpty();
	}

	@Test
	void aForgedWriteNeverReachesIt() throws Exception {
		String session = signIn();

		for (String[] forged : new String[][] {{"X-XSRF-TOKEN", "forged"}, {"Origin", "https://evil.example"}}) {
			for (HttpRequest.Builder write : writes(session)) {
				assertError(send(write.setHeader(forged[0], forged[1])), 403, "CSRF_INVALID");
			}
		}
		assertThat(CARTS.received()).isEmpty();
	}

	@Test
	void itsRefusalsComeBackAsTheyAre() throws Exception {
		String session = signIn();
		CARTS.answerWith(error(409, "CART_FULL"));
		HttpResponse<String> full = send(add(session));
		assertThat(full.statusCode()).isEqualTo(409);
		assertThat(full.body()).contains("CART_FULL");

		CARTS.answerWith(exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "1");
			error(503, "STORE_UNAVAILABLE").handle(exchange);
		});
		HttpResponse<String> unavailable = send(add(session));
		assertThat(unavailable.statusCode()).isEqualTo(503);
		assertThat(unavailable.body()).contains("STORE_UNAVAILABLE");
		assertThat(unavailable.headers().firstValue("Retry-After")).hasValue("1");
	}

	@Test
	void whenItIsDownOnlyTheCartFails() throws Exception {
		String session = signIn();
		CARTS.answerWith(com.sun.net.httpserver.HttpExchange::close);

		assertError(get(CART, session), 503, "SERVICE_UNAVAILABLE");
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(get("/v1/customer/me", session).statusCode()).isEqualTo(200);
	}

	@Test
	void whatTheCustomerBuysIsInNoLogLine(CapturedOutput output) throws Exception {
		String session = signIn();
		String page = "{\"lines\":[{\"sku\":\"ZEBEDEE-SKU-1\",\"productName\":\"Quux kettle\"}]}";
		CARTS.answerWith(exchange -> StubService.answer(exchange, 200, page));
		assertThat(send(add(session)).body()).isEqualTo(page);
		assertThat(get(CART, session).body()).isEqualTo(page);
		CARTS.answerWith(error(409, "CART_FULL"));
		assertThat(send(add(session)).statusCode()).isEqualTo(409);
		CARTS.answerWith(com.sun.net.httpserver.HttpExchange::close);
		assertThat(send(add(session)).statusCode()).isEqualTo(503);
		assertThat(send(add(session).setHeader("X-XSRF-TOKEN", "forged")).statusCode()).isEqualTo(403);
		StubService.pause(500); // the log queue

		assertThat(output.getAll()).contains("POST " + LINES + " 200 ", "GET " + CART + " 200 ",
				"POST " + LINES + " 409 ", "POST " + LINES + " 503 ", "POST " + LINES + " 403 ");
		assertThat(output.getAll()).doesNotContain("ZEBEDEE", "Quux", "kettle");
	}
}
