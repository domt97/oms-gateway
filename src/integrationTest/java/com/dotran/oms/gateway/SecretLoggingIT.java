package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

import com.dotran.oms.gateway.support.EdgeIT;
import com.dotran.oms.gateway.support.StubService;

/** With the root logger at TRACE: no credential, query string or client address in any line, and the id in each. */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {"logging.level.root=TRACE",
		"logging.level.com.sun.net.httpserver=INFO"}) // the stub's own logger
class SecretLoggingIT extends EdgeIT {

	@Test
	void nothingSecretIsLoggedWhateverTheOutcome(CapturedOutput output) throws Exception {
		call("ok-1", STORE_READ);
		call("denied-1", "/v1/store/me/memberships");
		call("unknown-1", "/auth/sign-up");
		STORES.answerWith(com.sun.net.httpserver.HttpExchange::close);
		call("down-1", STORE_READ);
		STORES.answerWith(exchange -> {
			exchange.sendResponseHeaders(200, 100);
			exchange.getResponseBody().write("half".getBytes());
			exchange.getResponseBody().flush();
			exchange.close();
		});
		assertThatThrownBy(() -> call("cut-1", STORE_READ)).isInstanceOf(IOException.class);
		StubService.pause(500); // the log queue

		assertThat(output.getAll())
				.contains("GET " + STORE_READ + " 200 ")
				.contains("GET /v1/store/me/memberships 401 ")
				.contains("GET /auth/sign-up 404 ")
				.contains("GET " + STORE_READ + " 503 ")
				.contains("GET " + STORE_READ + " 200 cut-off ")
				.doesNotContain("s3cret");
		assertNoClientAddress(output);
		// Our own line and the error handler's, on whatever thread they ran.
		assertThat(output.getAll().lines().filter(line -> line.contains("Service unavailable: route=store")))
				.isNotEmpty().allMatch(line -> line.contains("requestId=down-1"));
		assertThat(output.getAll().lines().filter(line -> line.contains("Response cut off: route=store")))
				.isNotEmpty().allMatch(line -> line.contains("requestId=cut-1"));
		assertThat(output.getAll().lines().filter(line -> line.contains(" 200 cut-off ")))
				.isNotEmpty().allMatch(line -> line.contains("requestId=cut-1"));
	}

	@Test
	void aBrowserThatGoesAwayIsNeitherIdentifiedNorTakenForAnOutage(CapturedOutput output) throws Exception {
		STORES.answerWith(exchange -> {
			StubService.pause(1500);
			StubService.answer(exchange, 200, "late");
		});
		String partial = " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n";
		// Every connection to the service is taken, so nobody reads the third request's body yet.
		var first = http.sendAsync(request(STORE_READ).GET().build(), HttpResponse.BodyHandlers.ofString());
		var second = http.sendAsync(request(STORE_READ).GET().build(), HttpResponse.BodyHandlers.ofString());
		StubService.pause(200);
		sendAndReset("GET " + STORE_READ + partial + "X-Request-Id: gone-waiting\r\n\r\npart", 200);
		first.join();
		second.join();
		// Now the body is being sent on when the browser goes.
		sendAndReset("GET " + STORE_READ + partial + "X-Request-Id: gone-sending\r\n\r\npart", 300);
		// And here the service is already working on the answer.
		sendAndReset("GET " + STORE_READ + " HTTP/1.1\r\nHost: localhost\r\nX-Request-Id: gone-reading\r\n\r\n", 300);
		StubService.pause(700);

		assertNoClientAddress(output);
		// gone-waiting really found no free connection: that one is a 503, whoever still listens.
		assertThat(output.getAll().lines().filter(line -> line.contains("Service unavailable: route")))
				.allMatch(line -> line.contains("requestId=gone-waiting"));
		for (String id : new String[] {"gone-sending", "gone-reading"}) {
			assertThat(output.getAll().lines().filter(line -> line.contains("requestId=" + id)
					&& line.contains("oms.gateway.request"))).as(id).singleElement().asString()
					.contains(" client-closed ");
		}
	}

	private void assertNoClientAddress(CapturedOutput output) {
		assertThat(output.getAll().lines().filter(line -> line.matches(".*:" + port + " [-!] R:.*"))).isEmpty();
	}

	private void call(String id, String path) throws Exception {
		send(request(path + "?token=s3cret-query").header("X-Request-Id", id)
				.header("Authorization", "Bearer s3cret-token").header("Cookie", "OMS_SESSION=s3cret-session")
				.header("X-XSRF-TOKEN", "s3cret-xsrf").GET());
	}
}
