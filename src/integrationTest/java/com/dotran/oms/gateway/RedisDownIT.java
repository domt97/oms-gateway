package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

import com.dotran.oms.gateway.support.SessionIT;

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
