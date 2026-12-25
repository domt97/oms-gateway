package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/**
 * The customer's own profile (ADR 0010): only with a session, whose token names the customer, and its name and phone in
 * no log line, with the root logger at TRACE.
 */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {"logging.level.root=TRACE", "logging.level.com.sun.net.httpserver=INFO",
		"logging.level.org.testcontainers=INFO", "logging.level.com.github.dockerjava=INFO", "logging.level.tc=INFO"})
class CustomerRouteIT extends SessionIT {

	private static final String PROFILE = "/v1/customer/me";
	private static final String BODY = "{\"name\":\"Zebedee Quux\",\"phone\":\"+84905550005\",\"revision\":\"r1\"}";

	private HttpRequest.Builder save(String session) {
		return post(PROFILE, "", session).header("X-Expected-User", USER).PUT(BodyPublishers.ofString(BODY));
	}

	@Test
	void aSignedInCustomersCallsReachOnlyCustomerServiceWithTheSessionsToken() throws Exception {
		String session = signIn();
		CUSTOMERS.answerWith(exchange -> {
			exchange.getResponseHeaders().set("Cache-Control", "no-store");
			StubService.answer(exchange, 200, "customers");
		});

		HttpResponse<String> read = get(PROFILE, session);
		assertThat(read.body()).isEqualTo("customers");
		assertThat(read.headers().allValues("Cache-Control")).containsExactly("no-store");
		assertThat(send(save(session)).statusCode()).isEqualTo(200);
		assertThat(send(post(PROFILE, "", session).header("X-Expected-User", USER).DELETE()).statusCode()).isEqualTo(200);

		assertThat(CUSTOMERS.received()).extracting(StubService.Received::method).containsExactly("GET", "PUT", "DELETE");
		assertThat(CUSTOMERS.received()).allSatisfy(got -> {
			assertThat(got.uri()).isEqualTo(PROFILE);
			assertThat(sentToken(got)).startsWith("Bearer s3cret-access-");
			assertThat(got.headers().keySet()).noneMatch(name -> name.equalsIgnoreCase("cookie"));
		});
		assertThat(CUSTOMERS.received().get(1).body()).isEqualTo(BODY);
		assertThat(CUSTOMERS.received().subList(1, 3))
				.allSatisfy(got -> assertThat(got.headers().get("X-Expected-User")).containsExactly(USER));
		assertThat(STORES.received()).isEmpty();
		assertThat(INVENTORY.received()).isEmpty();
		assertThat(ORDERS.received()).isEmpty();
		assertThat(CARTS.received()).isEmpty();
	}

	@Test
	void aForgedWriteNeverReachesIt() throws Exception {
		String session = signIn();

		for (String[] forged : new String[][] {{"X-XSRF-TOKEN", "forged"}, {"Origin", "https://evil.example"}}) {
			assertError(send(save(session).setHeader(forged[0], forged[1])), 403, "CSRF_INVALID");
			assertError(send(save(session).setHeader(forged[0], forged[1]).DELETE()), 403, "CSRF_INVALID");
		}
		assertThat(CUSTOMERS.received()).isEmpty();
	}

	@Test
	void itsRefusalsComeBackAsTheyAre() throws Exception {
		String session = signIn();
		CUSTOMERS.answerWith(error(409, "SIGNED_IN_USER_CHANGED"));
		HttpResponse<String> conflict = send(save(session));
		assertThat(conflict.statusCode()).isEqualTo(409);
		assertThat(conflict.body()).contains("SIGNED_IN_USER_CHANGED");

		CUSTOMERS.answerWith(exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "1");
			error(503, "CUSTOMER_BUSY").handle(exchange);
		});
		HttpResponse<String> busy = send(save(session));
		assertThat(busy.statusCode()).isEqualTo(503);
		assertThat(busy.body()).contains("CUSTOMER_BUSY");
		assertThat(busy.headers().firstValue("Retry-After")).hasValue("1");
	}

	@Test
	void whenItIsDownOnlyTheProfileFails() throws Exception {
		String session = signIn();
		CUSTOMERS.answerWith(com.sun.net.httpserver.HttpExchange::close);

		assertError(get(PROFILE, session), 503, "SERVICE_UNAVAILABLE");
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
	}

	@Test
	void nameAndPhoneAreInNoLogLine(CapturedOutput output) throws Exception {
		String session = signIn();
		String profile = BODY.replace("}", ",\"customerId\":\"" + USER + "\"}");
		CUSTOMERS.answerWith(exchange -> StubService.answer(exchange, 200, profile));
		assertThat(send(save(session)).body()).isEqualTo(profile);
		assertThat(get(PROFILE, session).body()).isEqualTo(profile);
		CUSTOMERS.answerWith(error(409, "PROFILE_CHANGED"));
		assertThat(send(save(session)).statusCode()).isEqualTo(409);
		CUSTOMERS.answerWith(com.sun.net.httpserver.HttpExchange::close);
		assertThat(send(save(session)).statusCode()).isEqualTo(503);
		assertThat(send(save(session).setHeader("X-XSRF-TOKEN", "forged")).statusCode()).isEqualTo(403);
		StubService.pause(500); // the log queue

		assertThat(output.getAll()).contains("PUT " + PROFILE + " 200 ", "GET " + PROFILE + " 200 ",
				"PUT " + PROFILE + " 409 ", "PUT " + PROFILE + " 503 ", "PUT " + PROFILE + " 403 ");
		assertThat(output.getAll()).doesNotContain("Zebedee", "Quux", "84905550005");
	}
}
