package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/** Sign-up and sign out everywhere. */
class AccountIT extends SessionIT {

	private static final String BODY = "{\"username\":\"lan.nguyen\",\"password\":\"s3cret-password\"}";

	@Test
	void aSignUpCreatesTheUserAndSignsNobodyIn() throws Exception {
		HttpResponse<String> response = send(post("/auth/sign-up", BODY).header("X-Oms-Client-Ip", "6.6.6.6"));
		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.body()).isEqualTo("{\"userId\":\"" + USER + "\"}");
		assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
		StubService.Received asked = asked("users").get(0);
		assertThat(asked.body()).isEqualTo(BODY);
		assertThat(sentToken(asked)).isEqualTo("Bearer s3cret-service-token");
		assertThat(asked.headers().get("X-Oms-Client-Ip")).containsExactly("127.0.0.1");
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	@Test
	void aSignUpLeavesTheSessionOfTheBrowserAlone() throws Exception {
		String session = signIn();
		assertThat(send(post("/auth/sign-up", BODY, session)).statusCode()).isEqualTo(201);
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
	}

	@ParameterizedTest
	@CsvSource(nullValues = "-", value = {"400, VALIDATION, 400, VALIDATION, -", "409, HANDLE_TAKEN, 409, HANDLE_TAKEN, -",
			"422, PASSWORD_POLICY, 422, PASSWORD_POLICY, -", "503, AUTH_UNAVAILABLE, 503, AUTH_UNAVAILABLE, 77",
			"401, UNAUTHENTICATED, 503, AUTH_UNAVAILABLE, 5", "403, FORBIDDEN, 503, AUTH_UNAVAILABLE, 5",
			"500, -, 503, AUTH_UNAVAILABLE, 5", "409, -, 503, AUTH_UNAVAILABLE, 77", "201, -, 503, AUTH_UNAVAILABLE, 77",
			"200, -, 503, AUTH_UNAVAILABLE, 77"})
	void signUpAnswers(int status, String code, int answered, String answeredCode, String retryAfter) throws Exception {
		AUTH.answerWith(only("users", exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "77");
			error(status, code).handle(exchange);
		}, authWorks()));
		HttpResponse<String> response = send(post("/auth/sign-up", BODY));
		assertError(response, answered, answeredCode);
		assertThat(response.headers().firstValue("Retry-After").orElse(null)).isEqualTo(retryAfter);
		assertThat(asked("users")).hasSize(1);
	}

	/** oms-web shows the text as it is. An empty password is auth-service's 400 too: then the text names both. */
	@ParameterizedTest
	@CsvSource({"ab, s3cret-password, 'The username must have 3 to 64 characters: letters a-z, digits, dot, underscore or "
			+ "hyphen, with at least one letter. It must not start with service-account-'",
			"lan.nguyen, '', Invalid username or password format", "ab, '', Invalid username or password format"})
	void aRefusedSignUpSaysWhatAUsernameMayBe(String username, String password, String text) throws Exception {
		AUTH.answerWith(only("users", error(400, "VALIDATION"), authWorks()));
		HttpResponse<String> response = send(post("/auth/sign-up",
				"{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"));
		assertError(response, 400, "VALIDATION");
		assertThat(response.body()).contains("\"error\":\"" + text + "\"");
		assertThat(asked("users")).hasSize(1); // it decides, and audits the refusal
	}

	@Test
	void whatIsNoSignUpNeverReachesAuthService() throws Exception {
		assertError(send(post("/auth/sign-up", "{\"username\":\"a\"}")), 400, "VALIDATION");
		assertError(send(post("/auth/sign-up", "a=b").setHeader("Content-Type", "text/plain")), 415,
				"UNSUPPORTED_MEDIA_TYPE");
		assertError(send(post("/auth/sign-up", "{\"username\":\"" + "x".repeat(4096) + "\"}")), 413, "PAYLOAD_TOO_LARGE");
		assertThat(AUTH.received()).isEmpty();
	}

	@Test
	void signOutEverywhereEndsThisSessionToo() throws Exception {
		String session = signIn();
		HttpResponse<String> response = send(post("/auth/sign-out-everywhere", "{}", session));
		assertThat(response.statusCode()).isEqualTo(204);
		assertThat(cookies(response).get("OMS_SESSION").getMaxAge()).isZero();
		assertThat(cookies(response)).containsKey("XSRF-TOKEN");
		assertThat(asked("users/" + USER + "/sessions/sign-out")).singleElement()
				.satisfies(call -> assertThat(call.body()).isEqualTo("{}"));
		assertError(get("/auth/me", session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	@ParameterizedTest
	@CsvSource(nullValues = "-", value = {"503, AUTH_UNAVAILABLE, 77", "500, -, 5", "400, VALIDATION, 77",
			"401, UNAUTHENTICATED, 5", "403, FORBIDDEN, 5", "200, -, 77"})
	void aSignOutEverywhereThatFailedKeepsTheSession(int status, String code, String retryAfter) throws Exception {
		String session = signIn();
		AUTH.answerWith(only("sign-out", exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "77");
			error(status, code).handle(exchange);
		}, authWorks()));
		HttpResponse<String> response = send(post("/auth/sign-out-everywhere", "{}", session));
		assertError(response, 503, "AUTH_UNAVAILABLE");
		assertThat(response.headers().firstValue("Retry-After")).hasValue(retryAfter);
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
	}

	@Test
	void accountActionsNeedASession() throws Exception {
		for (String cookie : new String[] {"a=b", "OMS_SESSION=" + USER}) {
			assertError(send(post("/auth/sign-out-everywhere", "{}", cookie)), 401, "UNAUTHENTICATED");
			assertError(send(changePassword(cookie)), 401, "UNAUTHENTICATED");
		}
		assertThat(AUTH.received()).isEmpty();
	}
}
