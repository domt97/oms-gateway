package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import com.dotran.oms.gateway.auth.ServiceTokenHolder;
import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;
import com.sun.net.httpserver.HttpHandler;

/** Every outcome of a password change and its races (BR-USR-11). */
class PasswordChangeIT extends SessionIT {

	private static final String CHANGE = "users/" + USER + "/password";

	@Autowired
	private ServiceTokenHolder serviceToken;

	private final CountDownLatch arrived = new CountDownLatch(1);
	private final CountDownLatch go = new CountDownLatch(1);

	/** The change waits at auth-service until {@link #go}. */
	private CompletableFuture<HttpResponse<String>> held(String session, HttpHandler then) throws Exception {
		AUTH.answerWith(only("password", exchange -> {
			arrived.countDown();
			try {
				go.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			then.handle(exchange);
		}, authWorks()));
		CompletableFuture<HttpResponse<String>> change = http.sendAsync(changePassword(session).build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();
		return change;
	}

	private static String sessionOf(HttpResponse<String> response) {
		return "OMS_SESSION=" + cookies(response).get("OMS_SESSION").getValue();
	}

	private void assertNothingLeft() {
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
		assertThat(redis.keys("oms:gw:pwchange:*")).isEmpty();
	}

	@ParameterizedTest
	@CsvSource({"true", "false"})
	void changedGoesOnUnderANewSessionIdWithTheNewTokens(boolean others) throws Exception {
		String before = signIn();
		AUTH.answerWith(only("password", exchange -> StubService.answer(exchange, 200, passwordChanged(others)), authWorks()));
		HttpResponse<String> response = send(changePassword(before).header("X-Oms-Client-Ip", "6.6.6.6"));
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		assertThat(response.body()).isEqualTo("{\"signedIn\":true,\"otherSessionsSignedOut\":" + others + "}");
		assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");

		StubService.Received asked = asked(CHANGE).get(0);
		assertThat(asked.body())
				.isEqualTo("{\"currentPassword\":\"s3cret-password\",\"newPassword\":\"s3cret-new-password\"}");
		assertThat(asked.headers().get("X-Oms-Client-Ip")).containsExactly("127.0.0.1");

		String after = sessionOf(response);
		assertThat(after).isNotEqualTo(before);
		assertThat(get("/auth/me", before).statusCode()).isEqualTo(401);
		assertThat(get("/auth/me", after).body()).isEqualTo("{\"userId\":\"" + USER + "\",\"displayName\":\"lan.nguyen\"}");
		assertThat(get(STAFF_READ, after).statusCode()).isEqualTo(200);
		awaitSignOuts(1);
		String newRefresh = sentToken(STORES.received().get(0)).replace("Bearer s3cret-access-", "s3cret-refresh-") + "\"";
		assertThat(asked("sign-outs").get(0).body()).as("the old tokens end, not the new ones").doesNotContain(newRefresh);
		only("oms:gw:tokens:*");
		assertThat(redis.getExpire(only("oms:gw:session:sessions:*"))).isBetween(1790L, 1800L);
		assertThat(redis.keys("oms:gw:pwchange:*")).isEmpty();
	}

	/** auth-service's list {@code changePasswordAllowList}, without 401 SESSION_ENDED: the session is kept. */
	@ParameterizedTest
	@CsvSource(nullValues = "-", value = {"400, VALIDATION, 400, VALIDATION, -",
			"422, CURRENT_PASSWORD_INVALID, 422, CURRENT_PASSWORD_INVALID, -", "422, PASSWORD_POLICY, 422, PASSWORD_POLICY, -",
			"429, RATE_LIMITED, 429, RATE_LIMITED, 77", "503, AUTH_UNAVAILABLE, 503, AUTH_UNAVAILABLE, 77",
			"401, UNAUTHENTICATED, 503, AUTH_UNAVAILABLE, 5", "403, FORBIDDEN, 503, AUTH_UNAVAILABLE, 5",
			"413, PAYLOAD_TOO_LARGE, 503, AUTH_UNAVAILABLE, 5", "415, UNSUPPORTED_MEDIA_TYPE, 503, AUTH_UNAVAILABLE, 5"})
	void notChangedKeepsTheSession(int status, String code, int answered, String answeredCode, String retryAfter)
			throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "77");
			error(status, code).handle(exchange);
		}, authWorks()));
		HttpResponse<String> response = send(changePassword(session));
		assertError(response, answered, answeredCode);
		assertThat(response.headers().firstValue("Retry-After").orElse(null)).isEqualTo(retryAfter);
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
		assertThat(redis.keys("oms:gw:pwchange:*")).isEmpty();
		assertThat(asked("sign-outs")).isEmpty();
	}

	/** Every other answer: the password may be a new one. */
	@ParameterizedTest
	@CsvSource(nullValues = "-", value = {"503, PASSWORD_CHANGE_UNKNOWN, 77", "500, -, 5", "502, -, 5",
			"503, -, 5", "200, -, 77", "204, -, 77", "404, NOT_FOUND, 77", "401, -, 77", "422, -, 77", "422, OTHER, 77", "400, -, 77"})
	void maybeChangedEndsTheSession(int status, String code, String retryAfter) throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "77");
			if (status == 204) {
				StubService.answer(exchange, 204, "");
				return;
			}
			error(status, code).handle(exchange);
		}, authWorks()));
		HttpResponse<String> response = send(changePassword(session));
		assertError(response, 503, "PASSWORD_CHANGE_UNKNOWN");
		assertThat(response.headers().firstValue("Retry-After")).hasValue(retryAfter);
		assertError(get("/auth/me", session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertNothingLeft();
	}

	@Test
	void aLostAnswerEndsTheSessionAndIsNeverAskedAgain() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", com.sun.net.httpserver.HttpExchange::close, authWorks()));
		assertError(send(changePassword(session)), 503, "PASSWORD_CHANGE_UNKNOWN");
		assertThat(asked(CHANGE)).hasSize(1);
		awaitSignOuts(1);
		assertNothingLeft();
	}

	@Test
	void changedButSignedOut() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> StubService.answer(exchange, 200,
				"{\"outcome\":\"CHANGED_SIGNED_OUT\",\"otherSessionsSignedOut\":false}"), authWorks()));
		HttpResponse<String> response = send(changePassword(session));
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualTo("{\"signedIn\":false,\"otherSessionsSignedOut\":false}");
		assertError(get("/auth/me", session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertNothingLeft();
	}

	@Test
	void changedWithTokensThatCannotBeUsedSignsOut() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> StubService.answer(exchange, 200,
				"{\"outcome\":\"CHANGED\",\"otherSessionsSignedOut\":true,\"refreshToken\":\"s3cret-orphan\"}"), authWorks()));
		HttpResponse<String> response = send(changePassword(session));
		assertThat(response.body()).isEqualTo("{\"signedIn\":false,\"otherSessionsSignedOut\":true}");
		awaitSignOuts(2);
		assertThat(asked("sign-outs")).anyMatch(call -> call.body().contains("s3cret-orphan"));
		assertNothingLeft();
	}

	@Test
	void anAccountThatLeftStaffIsSignedOut() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", error(401, "SESSION_ENDED"), authWorks()));
		assertError(send(changePassword(session)), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertNothingLeft();
	}

	@Test
	void whatIsNoPasswordChangeNeverReachesAuthService() throws Exception {
		String session = signIn();
		AUTH.received().clear();
		assertError(send(post("/auth/password", "{\"currentPassword\":\"a\"}", session)), 400, "VALIDATION");
		assertError(send(post("/auth/password", "{", session).setHeader("Content-Type", "text/plain")), 415,
				"UNSUPPORTED_MEDIA_TYPE");
		assertThat(AUTH.received()).isEmpty();
		assertThat(redis.keys("oms:gw:pwchange:*")).isEmpty();
	}

	@Test
	void oneChangeAtATimePerUser() throws Exception {
		String session = signIn();
		String otherBrowser = signIn();
		CompletableFuture<HttpResponse<String>> first = held(session, authWorks());
		assertThat(redis.getExpire(only("oms:gw:pwchange:*"), TimeUnit.MILLISECONDS)).isBetween(15_000L, 20_000L);
		assertError(send(changePassword(session)), 409, "PASSWORD_CHANGE_IN_PROGRESS");
		assertError(send(changePassword(otherBrowser)), 409, "PASSWORD_CHANGE_IN_PROGRESS");
		go.countDown();
		assertThat(first.join().statusCode()).isEqualTo(200);
		assertThat(asked(CHANGE)).hasSize(1);
		// The same form sent again with the old cookie: not counted as a wrong password.
		assertError(send(changePassword(session)), 401, "UNAUTHENTICATED");
		assertThat(asked(CHANGE)).hasSize(1);
	}

	/** A sign-out in another tab wins: the change does not sign the user in again. */
	@Test
	void aSignOutDuringTheChangeStays() throws Exception {
		String session = signIn();
		CompletableFuture<HttpResponse<String>> change = held(session, authWorks());
		assertThat(send(post("/auth/logout", "{}", session)).statusCode()).isEqualTo(204);
		go.countDown();
		assertThat(change.join().body()).isEqualTo("{\"signedIn\":false,\"otherSessionsSignedOut\":true}");
		assertThat(change.join().headers().allValues("Set-Cookie")).isEmpty();
		awaitSignOuts(2);
		assertNothingLeft();
	}

	/** The new sign-in keeps its session; its cookie is not touched. */
	@Test
	void aSignInDuringTheChangeStays() throws Exception {
		String session = signIn();
		CompletableFuture<HttpResponse<String>> change = held(session, authWorks());
		String newer = signIn(session);
		go.countDown();
		assertThat(change.join().body()).isEqualTo("{\"signedIn\":false,\"otherSessionsSignedOut\":true}");
		assertThat(change.join().headers().allValues("Set-Cookie")).isEmpty();
		assertThat(get("/auth/me", newer).statusCode()).isEqualTo(200);
	}

	/** The identity provider has ended the old session, the new tokens are not stored yet. */
	@Test
	void aRefreshRefusedDuringTheChangeDoesNotEndTheSession() throws Exception {
		accessSeconds = 62;
		String session = signIn();
		CompletableFuture<HttpResponse<String>> change = held(session, authWorks());
		StubService.pause(2500);
		HttpHandler now = only("refreshes", error(401, "SESSION_ENDED"), authWorks());
		AUTH.answerWith(now);
		HttpResponse<String> refused = get(STAFF_READ, session);
		assertError(refused, 503, "AUTH_UNAVAILABLE");
		assertThat(refused.headers().firstValue("Retry-After")).hasValue("2");
		go.countDown();
		assertThat(change.join().body()).contains("\"signedIn\":true");
		assertThat(get(STAFF_READ, sessionOf(change.join())).statusCode()).isEqualTo(200);
	}

	/** Nobody received the new cookie: nothing stays open. */
	@Test
	void aBrowserThatLeavesDuringTheChangeLeavesNoSession() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> {
			StubService.pause(800);
			authWorks().handle(exchange);
		}, authWorks()));
		String body = "{\"currentPassword\":\"s3cret-password\",\"newPassword\":\"s3cret-new-password\"}";
		sendAndReset("POST /auth/password HTTP/1.1\r\nHost: localhost\r\nOrigin: " + ORIGIN + "\r\nX-XSRF-TOKEN: x\r\n"
				+ "Cookie: XSRF-TOKEN=x; " + session + "\r\nContent-Type: application/json\r\nContent-Length: "
				+ body.length() + "\r\n\r\n" + body, 300);
		awaitSignOuts(2);
		assertNothingLeft();
	}

	/** Nothing was sent, so nothing was changed. */
	@Test
	void withoutAServiceTokenNothingChangesAndNobodyIsSignedOut() throws Exception {
		String session = signIn();
		KEYCLOAK.answerWith(error(500, null));
		try {
			ReflectionTestUtils.setField(serviceToken, "held", null);
			assertError(send(changePassword(session)), 503, "AUTH_UNAVAILABLE");
			assertError(send(post("/auth/sign-out-everywhere", "{}", session)), 503, "AUTH_UNAVAILABLE");
		}
		finally {
			KEYCLOAK.answerWith(serviceTokens());
		}
		assertThat(asked(CHANGE)).isEmpty();
		assertThat(redis.keys("oms:gw:pwchange:*")).isEmpty();
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
	}

	@Test
	void withTheBreakerOpenNothingChangesAndNobodyIsSignedOut() throws Exception {
		String session = signIn();
		breakers.circuitBreaker("auth-account").transitionToOpenState();
		assertError(send(changePassword(session)), 503, "AUTH_UNAVAILABLE");
		assertThat(asked(CHANGE)).isEmpty();
		assertThat(redis.keys("oms:gw:pwchange:*")).isEmpty();
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
	}

	/** Lease gone, and a refused refresh has ended the session: the change does not bring it back, nothing stays open. */
	@Test
	void aLeaseThatEndsTooEarlyLeavesNothingOpen() throws Exception {
		accessSeconds = 62;
		String session = signIn();
		CompletableFuture<HttpResponse<String>> change = held(session, authWorks());
		StubService.pause(2500);
		redis.delete(only("oms:gw:pwchange:*"));
		AUTH.answerWith(only("refreshes", error(401, "SESSION_ENDED"), authWorks()));
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
		go.countDown();
		assertThat(change.join().body()).isEqualTo("{\"signedIn\":false,\"otherSessionsSignedOut\":true}");
		awaitSignOuts(2);
		assertNothingLeft();
	}

	/** Shorter than the retries: the session is gone although the first delete failed. */
	@Test
	void aShortRedisFailureDoesNotSaveTheSessionOfAnUnknownChange() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> {
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			CompletableFuture.runAsync(() -> REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec(),
					CompletableFuture.delayedExecutor(400, TimeUnit.MILLISECONDS));
			error(500, null).handle(exchange);
		}, authWorks()));
		assertError(send(changePassword(session)), 503, "PASSWORD_CHANGE_UNKNOWN");
		assertError(get("/auth/me", session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	@Test
	void aShortRedisFailureAfterTheChangeLosesNothing() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("password", exchange -> {
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			CompletableFuture.runAsync(() -> REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec(),
					CompletableFuture.delayedExecutor(400, TimeUnit.MILLISECONDS));
			authWorks().handle(exchange);
		}, authWorks()));
		long start = System.nanoTime();
		HttpResponse<String> response = send(changePassword(session));
		assertThat(response.body()).isEqualTo("{\"signedIn\":true,\"otherSessionsSignedOut\":true}");
		assertThat(took(start)).isLessThan(Duration.ofSeconds(3));
		assertThat(get(STAFF_READ, sessionOf(response)).statusCode()).isEqualTo(200);
	}
}
