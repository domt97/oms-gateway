package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.annotation.DirtiesContext;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/** Redis stops answering: honest 503s, quickly, and what needs no session keeps working. */
@DirtiesContext
class RedisDownIT extends SessionIT {

	@Test
	void aStalledRedis() throws Exception {
		String session = signIn();
		AUTH.received().clear();
		REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
		try {
			for (String path : new String[] {STAFF_READ, "/auth/me"}) {
				long start = System.nanoTime();
				HttpResponse<String> response = get(path, session);
				assertThat(took(start)).isLessThan(Duration.ofMillis(500));
				assertError(response, 503, "AUTH_UNAVAILABLE");
				assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
			}
			long start = System.nanoTime();
			assertError(send(login("lan", "s3cret-password")), 503, "AUTH_UNAVAILABLE");
			assertThat(took(start)).isLessThan(Duration.ofMillis(500));
			assertThat(asked("sign-ins")).as("fails closed").isEmpty();

			assertError(send(post("/auth/sign-up", "{\"username\":\"lan\",\"password\":\"s3cret-password\"}")), 503,
					"AUTH_UNAVAILABLE");
			assertError(send(changePassword(session)), 503, "AUTH_UNAVAILABLE");
			assertError(send(post("/auth/sign-out-everywhere", "{}", session)), 503, "AUTH_UNAVAILABLE");
			assertThat(AUTH.received()).isEmpty();

			HttpResponse<String> out = send(post("/auth/logout", "{}", session));
			assertThat(out.statusCode()).isEqualTo(204);
			assertThat(cookies(out).get("OMS_SESSION").getMaxAge()).isZero();

			assertThat(get(STORE_READ, session).statusCode()).isEqualTo(200);
			assertError(get(STAFF_READ, "a=b"), 401, "UNAUTHENTICATED");
		}
		finally {
			REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
		}
	}

	/**
	 * Redis fails for longer than the retries, and auth-service did not sign the old session out: the identity provider
	 * is still told to end it, with the token read before.
	 */
	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void redisGoesAwayWhileThePasswordIsChanged(boolean answered) throws Exception {
		accessSeconds = 62;
		String session = signIn();
		String oldRefresh = oldRefreshToken(session);
		AUTH.answerWith(only("password", exchange -> {
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			(answered ? changedOthersOpen() : error(500, null)).handle(exchange);
		}, authWorks()));
		HttpResponse<String> response;
		try {
			response = send(changePassword(session));
			// The old tokens are ended while Redis is still away.
			await(() -> asked("sign-outs").stream().anyMatch(call -> call.body().contains(oldRefresh)));
		}
		finally {
			REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
		}
		if (answered) {
			assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
			assertThat(response.body()).isEqualTo("{\"signedIn\":false,\"otherSessionsSignedOut\":false}");
			await(() -> asked("sign-outs").size() == 2); // and the new tokens nobody holds
		}
		else {
			assertError(response, 503, "PASSWORD_CHANGE_UNKNOWN");
		}
		redis.delete(redis.keys("oms:gw:pwchange:*"));
		StubService.pause(2500);
		AUTH.answerWith(only("refreshes", error(401, "SESSION_ENDED"), authWorks()));
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
	}

	private com.sun.net.httpserver.HttpHandler changedOthersOpen() {
		return exchange -> StubService.answer(exchange, 200, passwordChanged(false));
	}

	/** The stub numbers the access and refresh token of one sign-in alike. */
	private String oldRefreshToken(String session) throws Exception {
		get(STAFF_READ, session);
		return sentToken(STORES.received().get(0)).replace("Bearer s3cret-access-", "s3cret-refresh-") + "\"";
	}

	@Test
	void redisGoesAwayAfterASignOutEverywhere() throws Exception {
		String session = signIn();
		AUTH.answerWith(only("sign-out", exchange -> {
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			authWorks().handle(exchange);
		}, authWorks()));
		HttpResponse<String> response;
		try {
			response = send(post("/auth/sign-out-everywhere", "{}", session));
		}
		finally {
			REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
		}
		assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
		assertThat(cookies(response).get("OMS_SESSION").getMaxAge()).isZero();
	}

	@Test
	void redisGoesAwayWhileThePasswordIsChecked() throws Exception {
		AUTH.answerWith(only("sign-ins", exchange -> {
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			authWorks().handle(exchange);
		}, authWorks()));
		long start = System.nanoTime();
		HttpResponse<String> response;
		try {
			response = send(login("lan", "s3cret-password"));
		}
		finally {
			REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
		}
		// As a wrong password: a 503 would tell that this one was right.
		assertError(response, 401, "INVALID_CREDENTIALS");
		assertThat(took(start)).isBetween(Duration.ofMillis(1140), Duration.ofMillis(1600));
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
		awaitSignOuts(1);
	}
}
