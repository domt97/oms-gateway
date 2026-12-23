package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/**
 * Release blocker (ADR 0009): with the root logger at TRACE, no password, token, session id, name or key of a sign-in,
 * a refresh, a relayed call or a sign-out in any line.
 */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {"logging.level.root=TRACE", "logging.level.com.sun.net.httpserver=INFO",
		"logging.level.org.testcontainers=INFO", "logging.level.com.github.dockerjava=INFO", "logging.level.tc=INFO"})
class SessionLoggingIT extends SessionIT {

	@Test
	void nothingSecretIsLogged(CapturedOutput output) throws Exception {
		accessSeconds = 50;
		String session = signIn();
		String id = session.substring("OMS_SESSION=".length());
		send(request(STAFF_READ).header("Cookie", session).header("X-Request-Id", "relay-1").GET());
		STORES.answerWith(com.sun.net.httpserver.HttpExchange::close);
		send(request(STAFF_READ).header("Cookie", session).header("X-Request-Id", "down-1").GET());
		AUTH.answerWith(only("sign-ins", error(500, null), authWorks()));
		send(login("lan.nguyen", "s3cret-password"));
		send(post("/auth/login", "{\"username\":\"lan.nguyen\",\"password\":\"s3cret-password\""));
		send(post("/auth/sign-up", "{\"username\":\"lan.nguyen\",\"password\":\"s3cret-password\"}"));
		HttpResponse<String> changed = send(changePassword(session));
		String second = "OMS_SESSION=" + cookies(changed).get("OMS_SESSION").getValue();
		AUTH.answerWith(only("password", error(500, null), authWorks()));
		send(changePassword(second));
		AUTH.answerWith(authWorks());
		String third = signIn();
		send(post("/auth/sign-out-everywhere", "{}", third));
		send(post("/auth/logout", "{}", session));
		await(() -> asked("sign-outs").size() >= 3);
		StubService.pause(500); // the log queue

		assertThat(output.getAll()).contains("GET " + STAFF_READ + " 200 ").contains("POST /auth/login 401 ")
				.contains("POST /auth/logout 204 ").contains("POST /auth/sign-up 201 ")
				.contains("POST /auth/password 200 ").contains("POST /auth/password 503 ")
				.contains("POST /auth/sign-out-everywhere 204 ");
		assertThat(output.getAll().lines().filter(line -> line.contains("s3cret") || line.contains("lan.nguyen")
				|| line.contains(id) || line.contains(second.substring(12)) || line.contains(third.substring(12)) || line.contains("test-only-") || line.contains("127.0.0.1:" + port + " "))).isEmpty();
		// Who and which request, on our own lines and on the error handler's.
		assertThat(output.getAll().lines().filter(line -> line.contains("GET " + STAFF_READ + " 200 "))).singleElement()
				.asString().contains("requestId=relay-1").contains("userId=" + USER);
		assertThat(output.getAll().lines().filter(line -> line.contains("Service unavailable: route=store")))
				.singleElement().asString().contains("requestId=down-1").contains("userId=" + USER);
	}
}
