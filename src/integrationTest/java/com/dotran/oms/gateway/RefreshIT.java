package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import com.dotran.oms.gateway.auth.ServiceTokenHolder;
import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;
import com.sun.net.httpserver.HttpHandler;

/** The access token's refresh and its races. A sign-in with fewer than 60 s left refreshes on the first request. */
class RefreshIT extends SessionIT {

	/** Holds {@code /refreshes} until released, then answers as {@code then} does. */
	private final class Held implements HttpHandler {
		final CountDownLatch arrived = new CountDownLatch(1);
		final CountDownLatch go = new CountDownLatch(1);
		private final HttpHandler then;

		Held(HttpHandler then) {
			this.then = then;
			AUTH.answerWith(only("refreshes", this, authWorks()));
		}

		void awaitArrived() throws InterruptedException {
			assertThat(arrived.await(5, TimeUnit.SECONDS)).as("a refresh is asked for").isTrue();
		}

		@Override
		public void handle(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
			arrived.countDown();
			try {
				go.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			then.handle(exchange);
		}
	}

	@Autowired
	private ServiceTokenHolder serviceToken;

	private String signInWith(int accessSeconds) throws Exception {
		this.accessSeconds = accessSeconds;
		return signIn();
	}

	private CompletableFuture<HttpResponse<String>> read(String session) {
		return http.sendAsync(request(STAFF_READ).header("Cookie", session).GET().build(),
				HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void aTokenAboutToEndIsRefreshedOnce() throws Exception {
		String session = signInWith(50);
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(asked("refreshes")).hasSize(1);
		assertThat(STORES.received()).extracting(SessionIT::sentToken).hasSize(2)
				.allMatch(token -> token.equals(sentToken(STORES.received().get(0))));
		assertThat(redis.opsForHash().get(only("oms:gw:tokens:*"), "gen")).isEqualTo("2");
		assertThat(redis.keys("oms:gw:refresh:*")).isEmpty();
	}

	@Test
	void manyRequestsWithAnEndedTokenShareOneRefresh() throws Exception {
		String session = signInWith(1);
		StubService.pause(1100);
		Held refresh = new Held(exchange -> StubService.answer(exchange, 200, tokens(USER, 300, false)));
		List<CompletableFuture<HttpResponse<String>>> all = IntStream.range(0, 8).mapToObj(i -> read(session)).toList();
		refresh.awaitArrived();
		StubService.pause(300);
		refresh.go.countDown();
		assertThat(all).allSatisfy(one -> assertThat(one.join().statusCode()).isEqualTo(200));
		assertThat(asked("refreshes")).hasSize(1);
		assertThat(STORES.received()).hasSize(8);
		assertThat(STORES.received().stream().map(SessionIT::sentToken).distinct()).hasSize(1);
	}

	@Test
	void whileOneRefreshesOthersUseTheTokenThatIsStillGood() throws Exception {
		String session = signInWith(50);
		Held refresh = new Held(authWorks());
		CompletableFuture<HttpResponse<String>> first = read(session);
		refresh.awaitArrived();
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(first).isNotDone();
		refresh.go.countDown();
		assertThat(first.join().statusCode()).isEqualTo(200);
	}

	@Test
	void aRefusedRefreshEndsTheSessionHereAndAtTheIdentityProvider() throws Exception {
		String session = signInWith(50);
		AUTH.answerWith(only("refreshes", error(401, "SESSION_ENDED"), authWorks()));
		HttpResponse<String> response = get(STAFF_READ, session);
		assertError(response, 401, "UNAUTHENTICATED");
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
		awaitSignOuts(1);
		assertThat(asked("sign-outs").get(0).body()).isEqualTo(asked("refreshes").get(0).body());
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
		assertThat(STORES.received()).isEmpty();
	}

	@Test
	void aRefusedRefreshDeletesNothingWhileThePasswordIsBeingChanged() throws Exception {
		String session = signInWith(50);
		redis.opsForValue().set("oms:gw:pwchange:" + USER, "x");
		AUTH.answerWith(only("refreshes", error(401, "SESSION_ENDED"), authWorks()));
		HttpResponse<String> response = get(STAFF_READ, session);
		assertError(response, 503, "AUTH_UNAVAILABLE");
		assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
		only("oms:gw:tokens:*");
		only("oms:gw:session:sessions:*");
	}

	@Test
	void aRefusedRefreshUsesTheNewerTokenAnotherInstanceStored() throws Exception {
		String session = signInWith(50);
		AUTH.answerWith(authWorks());
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200); // generation 2, a good token
		String set = only("oms:gw:tokens:*");
		var good = redis.opsForHash().entries(set);
		redis.delete(set);
		String second = signInWith(50); // a session to run the race on
		String other = redis.keys("oms:gw:tokens:*").iterator().next();
		Held refresh = new Held(error(401, "SESSION_ENDED"));
		CompletableFuture<HttpResponse<String>> request = read(second);
		refresh.awaitArrived();
		// The other instance's set would be sealed for this id: only the generation matters for "nothing is deleted".
		redis.opsForHash().put(other, "gen", "9");
		refresh.go.countDown();
		assertThat(request.join().statusCode()).isEqualTo(200);
		assertThat(good).isNotEmpty();
		assertThat(redis.hasKey(other)).isTrue();
		assertThat(asked("sign-outs")).isEmpty();
	}

	@Test
	void withoutAuthServiceTheTokenIsUsedUntilItEnds() throws Exception {
		String session = signInWith(3);
		AUTH.answerWith(only("refreshes", error(500, null), authWorks()));
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		StubService.pause(3000);
		HttpResponse<String> response = get(STAFF_READ, session);
		assertError(response, 503, "AUTH_UNAVAILABLE");
		assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
		only("oms:gw:session:sessions:*");
	}

	@Test
	void theGatewaysOwnTokenRefusedIsNotAnEndedSession() throws Exception {
		String session = signInWith(1);
		StubService.pause(1100);
		AUTH.answerWith(only("refreshes", error(401, "UNAUTHENTICATED"), authWorks()));
		assertError(get(STAFF_READ, session), 503, "AUTH_UNAVAILABLE");
		only("oms:gw:session:sessions:*");
	}

	@Test
	void anotherUsersTokensEndTheSession() throws Exception {
		String session = signInWith(50);
		AUTH.answerWith(only("refreshes",
				exchange -> StubService.answer(exchange, 200, tokens(USER.replace('1', '9'), 300, false)), authWorks()));
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertThat(STORES.received()).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	@Test
	void aSignOutDuringARefreshEndsTheNewTokensToo() throws Exception {
		String session = signInWith(1);
		StubService.pause(1100);
		Held refresh = new Held(exchange -> StubService.answer(exchange, 200, tokens(USER, 300, false)));
		CompletableFuture<HttpResponse<String>> request = read(session);
		refresh.awaitArrived();
		assertThat(send(post("/auth/logout", "{}", session)).statusCode()).isEqualTo(204);
		awaitSignOuts(1);
		refresh.go.countDown();
		assertThat(request.join().statusCode()).isEqualTo(401);
		awaitSignOuts(2);
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	@Test
	void aBrowserThatLeavesDuringARefreshDoesNotLoseTheSession() throws Exception {
		String session = signInWith(50);
		Held refresh = new Held(exchange -> StubService.answer(exchange, 200, tokens(USER, 300, false)));
		sendAndReset("GET " + STAFF_READ + " HTTP/1.1\r\nHost: localhost\r\nCookie: " + session + "\r\n\r\n", 300);
		refresh.awaitArrived();
		StubService.pause(200);
		refresh.go.countDown();
		await(() -> "2".equals(redis.opsForHash().get(only("oms:gw:tokens:*"), "gen")));
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(asked("refreshes")).hasSize(1);
	}

	@Test
	void tokensThatDoNotOpenEndTheSession() throws Exception {
		String session = signIn();
		String set = only("oms:gw:tokens:*");
		String ct = (String) redis.opsForHash().get(set, "ct");
		redis.opsForHash().put(set, "ct", (ct.charAt(20) == 'A' ? ct.substring(0, 20) + 'B' : ct.substring(0, 20) + 'A')
				+ ct.substring(21));
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	/** The identity provider has replaced the refresh token: the gateway must not lose the new one to a short failure. */
	@Test
	void aShortRedisFailureAfterTheRefreshLosesNothing() throws Exception {
		String session = signInWith(50);
		AUTH.answerWith(only("refreshes", exchange -> {
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			CompletableFuture.runAsync(() -> REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec(),
					CompletableFuture.delayedExecutor(400, TimeUnit.MILLISECONDS));
			authWorks().handle(exchange);
		}, authWorks()));
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(redis.opsForHash().get(only("oms:gw:tokens:*"), "gen")).isEqualTo("2");
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(asked("refreshes")).hasSize(1);
		assertThat(asked("sign-outs")).isEmpty();
	}

	/** Accepted by the plan: the user signs in again, and nothing stays open at the identity provider. */
	@Test
	void aLostRefreshAnswerEndsTheSessionAtTheNextRefresh() throws Exception {
		String session = signInWith(50);
		AUTH.answerWith(only("refreshes", com.sun.net.httpserver.HttpExchange::close, authWorks()));
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200); // the current token is still good
		AUTH.answerWith(only("refreshes", error(401, "SESSION_ENDED"), authWorks()));
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
	}

	/** The lease ended during a slow refresh and another request sent the same refresh token: refused, both end. */
	@Test
	void twoRefreshesAfterALostLeaseLeaveNothingOpen() throws Exception {
		String session = signInWith(50);
		Held refresh = new Held(exchange -> StubService.answer(exchange, 200, tokens(USER, 300, false)));
		CompletableFuture<HttpResponse<String>> slow = read(session);
		refresh.awaitArrived();
		redis.delete(only("oms:gw:refresh:*"));
		AUTH.answerWith(only("refreshes", error(401, "SESSION_ENDED"), authWorks()));
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
		refresh.go.countDown();
		assertThat(slow.join().statusCode()).isEqualTo(401);
		awaitSignOuts(2); // the refused token and the new one
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
	}

	@Test
	void withoutAServiceTokenAuthServiceIsNotAskedAndNobodyIsSignedOut() throws Exception {
		String session = signInWith(1);
		StubService.pause(1100);
		AUTH.received().clear();
		KEYCLOAK.answerWith(error(500, null));
		try {
			ReflectionTestUtils.setField(serviceToken, "held", null);
			assertError(get(STAFF_READ, session), 503, "AUTH_UNAVAILABLE");
			assertError(send(login("lan", "s3cret-password")), 503, "AUTH_UNAVAILABLE");
			assertThat(AUTH.received()).isEmpty();
			only("oms:gw:session:sessions:*");
		}
		finally {
			KEYCLOAK.answerWith(serviceTokens());
		}
	}
}
