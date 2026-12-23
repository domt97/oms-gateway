package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.connection.DataType;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/** Sign-in, {@code /auth/me}, sign-out, CSRF and Origin. */
class SignInIT extends SessionIT {

	@Test
	void aSignInOpensASessionWhoseTokenOnlyTheServicesSee() throws Exception {
		HttpResponse<String> response = send(login("lan.nguyen", "s3cret-password").header("X-Request-Id", "sign-1")
				.header("X-Oms-Client-Ip", "6.6.6.6"));

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualTo("{\"userId\":\"" + USER + "\",\"displayName\":\"lan.nguyen\"}");
		assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
		assertThat(response.headers().allValues("Set-Cookie")).hasSize(2)
				.allMatch(cookie -> cookie.contains("; Secure") && cookie.contains("SameSite=Lax") && cookie.contains("Path=/"))
				.anyMatch(cookie -> cookie.startsWith("OMS_SESSION=") && cookie.toLowerCase().contains("; httponly"))
				.anyMatch(cookie -> cookie.startsWith("XSRF-TOKEN=") && !cookie.toLowerCase().contains("httponly"));
		StubService.Received asked = asked("sign-ins").get(0);
		assertThat(asked.body()).isEqualTo("{\"username\":\"lan.nguyen\",\"password\":\"s3cret-password\"}");
		assertThat(sentToken(asked)).isEqualTo("Bearer s3cret-service-token");
		assertThat(asked.headers().get("X-Oms-Client-Ip")).containsExactly("127.0.0.1");
		assertThat(asked.headers().getFirst("X-Request-Id")).isEqualTo("sign-1");
		assertThat(asked.headers()).doesNotContainKeys("Cookie", "Origin", "X-xsrf-token");

		String session = "OMS_SESSION=" + cookies(response).get("OMS_SESSION").getValue();
		assertThat(get("/auth/me", session).body()).isEqualTo(response.body());
		assertThat(get(STAFF_READ, session).statusCode()).isEqualTo(200);
		assertThat(sentToken(STORES.received().get(0))).startsWith("Bearer s3cret-access-");
		assertThat(STORES.received().get(0).headers()).doesNotContainKey("Cookie");
		// An anonymous read never carries the token, also when the browser is signed in.
		get(STORE_READ, session);
		assertThat(STORES.received().get(1).headers()).doesNotContainKey("Authorization");
		// A write.
		assertThat(send(post("/v1/order/merchants/m/stores/s/orders/o/accept", "{}", session)).statusCode()).isEqualTo(200);
		assertThat(sentToken(ORDERS.received().get(0))).startsWith("Bearer s3cret-access-");
		assertThat(ORDERS.received().get(0).body()).isEqualTo("{}");
	}

	@Test
	void redisHoldsNoSecretAndEveryKeyEnds() throws Exception {
		signIn();
		assertThat(redis.keys("*")).hasSize(3).allMatch(key -> key.startsWith("oms:gw:"));
		for (String key : redis.keys("*")) {
			String value = redis.type(key) == DataType.HASH ? redis.opsForHash().entries(key).toString()
					: redis.opsForValue().get(key);
			assertThat(key + value).doesNotContain("s3cret").doesNotContain("127.0.0.1");
			assertThat(redis.getExpire(key)).as(key).isPositive();
		}
		assertThat(redis.getExpire(only("oms:gw:session:sessions:*"))).isBetween(1790L, 1800L);
		assertThat(redis.getExpire(only("oms:gw:tokens:*"))).isBetween(2090L, 2100L);
	}

	@Test
	void signingInAgainChangesTheSessionIdAndEndsTheOldTokens() throws Exception {
		String first = signIn();
		String oldRefresh = lastRefreshToken();
		String second = signIn(first);
		assertThat(second).isNotEqualTo(first);
		assertThat(get("/auth/me", first).statusCode()).isEqualTo(401);
		assertThat(get("/auth/me", second).statusCode()).isEqualTo(200);
		awaitSignOuts(1);
		assertThat(asked("sign-outs").get(0).body()).contains(oldRefresh);
		only("oms:gw:tokens:*");
		only("oms:gw:session:sessions:*");
	}

	@Test
	void twoSignInsOverOneSessionBothSucceed() throws Exception {
		String before = signIn();
		List<CompletableFuture<HttpResponse<String>>> both = List.of(
				http.sendAsync(login("lan", "s3cret-password", before).build(), HttpResponse.BodyHandlers.ofString()),
				http.sendAsync(login("lan", "s3cret-password", before).build(), HttpResponse.BodyHandlers.ofString()));
		for (CompletableFuture<HttpResponse<String>> one : both) {
			assertThat(one.join().statusCode()).isEqualTo(200);
			assertThat(get("/auth/me", "OMS_SESSION=" + cookies(one.join()).get("OMS_SESSION").getValue()).statusCode())
					.isEqualTo(200);
		}
	}

	/** A wrong password, and everything that fails after a right one may have been sent: one answer, one time. */
	@ParameterizedTest
	@CsvSource(nullValues = "-", value = {"401, INVALID_CREDENTIALS", "500, -", "500, INTERNAL_SERVER_ERROR", "502, -",
			"200, -", "404, NOT_FOUND", "401, -"})
	void everyRefusalLooksTheSame(int status, String code) throws Exception {
		AUTH.answerWith(only("sign-ins", error(status, code), authWorks()));
		long start = System.nanoTime();
		HttpResponse<String> response = send(login("lan", "s3cret-password"));
		assertThat(took(start)).isBetween(Duration.ofMillis(1140), Duration.ofMillis(1600));
		assertError(response, 401, "INVALID_CREDENTIALS");
		assertThat(response.body()).contains("\"error\":\"Invalid username or password\"");
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
	}

	@Test
	void aBrokenConnectionAfterThePasswordWasSentIsTheSameRefusal() throws Exception {
		AUTH.answerWith(com.sun.net.httpserver.HttpExchange::close);
		long start = System.nanoTime();
		assertError(send(login("lan", "s3cret-password")), 401, "INVALID_CREDENTIALS");
		assertThat(took(start)).isGreaterThan(Duration.ofMillis(1140));
		assertThat(asked("sign-ins")).as("never sent twice").hasSize(1);
	}

	@Test
	void anUnusableSessionIsEndedAtTheIdentityProvider() throws Exception {
		AUTH.answerWith(only("sign-ins", exchange -> StubService.answer(exchange, 200,
				"{\"userId\":\"no uuid\",\"displayName\":\"x\",\"accessToken\":\"a\",\"accessExpiresIn\":300,"
						+ "\"refreshToken\":\"s3cret-orphan\",\"refreshExpiresIn\":2100}"), authWorks()));
		assertError(send(login("lan", "s3cret-password")), 401, "INVALID_CREDENTIALS");
		awaitSignOuts(1);
		assertThat(asked("sign-outs").get(0).body()).contains("s3cret-orphan");
	}

	@ParameterizedTest
	@CsvSource({"429, RATE_LIMITED, 429, RATE_LIMITED, 77", "503, AUTH_UNAVAILABLE, 503, AUTH_UNAVAILABLE, 77",
			"400, VALIDATION, 400, VALIDATION, ", "401, UNAUTHENTICATED, 503, AUTH_UNAVAILABLE, 5",
			"403, FORBIDDEN, 503, AUTH_UNAVAILABLE, 5"})
	void answersThatSayNothingAboutThePassword(int status, String code, int answered, String answeredCode,
			String retryAfter) throws Exception {
		AUTH.answerWith(only("sign-ins", exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "77");
			error(status, code).handle(exchange);
		}, authWorks()));
		HttpResponse<String> response = send(login("lan", "s3cret-password"));
		assertError(response, answered, answeredCode);
		assertThat(response.headers().firstValue("Retry-After").orElse(null)).isEqualTo(retryAfter);
	}

	@Test
	void whatIsNoSignInNeverReachesAuthService() throws Exception {
		for (String body : new String[] {"", "{", "[]", "{\"username\":\"a\"}", "{\"username\":1,\"password\":\"b\"}",
				"{\"username\":\"a\",\"password\":null}"}) {
			HttpResponse<String> response = send(post("/auth/login", body));
			assertError(response, 400, "VALIDATION");
		}
		String big = "{\"username\":\"a\",\"password\":\"" + "x".repeat(4096) + "\"}";
		assertError(send(post("/auth/login", big)), 413, "PAYLOAD_TOO_LARGE");
		assertError(send(post("/auth/login", "a=b").setHeader("Content-Type", "application/x-www-form-urlencoded")), 415,
				"UNSUPPORTED_MEDIA_TYPE");
		assertThat(asked("sign-ins")).isEmpty();
	}

	@Test
	void everyWriteNeedsTheCsrfTokenAndOneOfOurOrigins() throws Exception {
		String session = signIn();
		AUTH.received().clear();
		for (String path : new String[] {"/auth/login", "/auth/logout", "/auth/sign-up", "/auth/password",
				"/auth/sign-out-everywhere", "/v1/store/merchants"}) {
			for (Map.Entry<String, HttpRequest.Builder> wrong : Map.of(
					"no origin", request(path).header("X-XSRF-TOKEN", "t").header("Cookie", session + "; XSRF-TOKEN=t"),
					"null origin", request(path).header("Origin", "null").header("X-XSRF-TOKEN", "t")
							.header("Cookie", session + "; XSRF-TOKEN=t"),
					"other origin", request(path).header("Origin", "http://localhost:" + port).header("X-XSRF-TOKEN", "t")
							.header("Cookie", session + "; XSRF-TOKEN=t"),
					"no header", request(path).header("Origin", ORIGIN).header("Cookie", session + "; XSRF-TOKEN=t"),
					"no cookie", request(path).header("Origin", ORIGIN).header("X-XSRF-TOKEN", "t").header("Cookie", session),
					"other token", request(path).header("Origin", ORIGIN).header("X-XSRF-TOKEN", "u")
							.header("Cookie", session + "; XSRF-TOKEN=t")).entrySet()) {
				HttpResponse<String> response = send(wrong.getValue().header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"a\",\"password\":\"b\"}")));
				assertThat(response.body()).as(path + " " + wrong.getKey()).contains("CSRF_INVALID");
				assertError(response, 403, "CSRF_INVALID");
			}
		}
		assertThat(AUTH.received()).isEmpty();
		assertThat(STORES.received()).isEmpty();
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
	}

	@Test
	void theCsrfTokenIsNotTakenFromAForm() throws Exception {
		HttpResponse<String> response = send(request("/auth/login").header("Origin", ORIGIN).header("Cookie", "XSRF-TOKEN=t")
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString("_csrf=t")));
		assertError(response, 403, "CSRF_INVALID");
	}

	@Test
	void theCsrfCookieIsSetOnRequest() throws Exception {
		HttpResponse<String> response = send(request("/auth/csrf").GET());
		assertThat(response.statusCode()).isEqualTo(204);
		String token = cookies(response).get("XSRF-TOKEN").getValue();
		assertThat(send(request("/auth/login").header("Origin", ORIGIN).header("X-XSRF-TOKEN", token)
				.header("Cookie", "XSRF-TOKEN=" + token).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"a\",\"password\":\"b\"}"))).statusCode())
				.isEqualTo(200);
		assertThat(cookies(get("/auth/csrf", "XSRF-TOKEN=" + token))).isEmpty();
	}

	@Test
	void signOutEndsEverythingAndAlwaysSucceeds() throws Exception {
		String session = signIn();
		String refresh = lastRefreshToken();
		HttpResponse<String> response = send(post("/auth/logout", "", session).setHeader("Content-Type", "text/plain"));
		assertThat(response.statusCode()).isEqualTo(204);
		assertThat(cookies(response).get("OMS_SESSION").getMaxAge()).isZero();
		assertThat(cookies(response)).containsKey("XSRF-TOKEN");
		assertError(get(STAFF_READ, session), 401, "UNAUTHENTICATED");
		awaitSignOuts(1);
		assertThat(asked("sign-outs").get(0).body()).contains(refresh);
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
		assertThat(redis.keys("oms:gw:session:*")).isEmpty();
		for (String none : new String[] {session, "OMS_SESSION=nonsense", "a=b"}) {
			assertThat(send(post("/auth/logout", "{}", none)).statusCode()).isEqualTo(204);
		}
	}

	@Test
	void withoutASessionEveryStaffPathIs401AndUnknownAuthPathsAre404() throws Exception {
		for (String cookie : new String[] {"a=b", "OMS_SESSION=nonsense", "OMS_SESSION=" + USER,
				"OMS_SESSION=" + USER + "; OMS_SESSION=" + USER}) {
			for (String path : new String[] {STAFF_READ, "/auth/me", "/v1/order/merchants/m/stores/s/orders"}) {
				HttpResponse<String> response = get(path, cookie);
				assertError(response, 401, "UNAUTHENTICATED");
				assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
			}
		}
		for (String path : new String[] {"/auth", "/auth/", "/auth/login/", "/auth/register", "/auth/password/x", "/auth/me/x"}) {
			assertError(get(path, "a=b"), 404, "NOT_FOUND");
		}
		assertThat(STORES.received()).isEmpty();
	}

	@Test
	void theManagementPortServesNothingOfTheEdge() throws Exception {
		String session = signIn();
		for (String path : new String[] {STAFF_READ, STORE_READ, "/v1/store/admin/merchants", "/auth/me", "/auth/csrf"}) {
			HttpResponse<String> response = http.send(HttpRequest
					.newBuilder(java.net.URI.create("http://localhost:" + managementPort + path)).header("Cookie", session)
					.build(), HttpResponse.BodyHandlers.ofString());
			assertThat(response.statusCode()).as(path).isEqualTo(401);
		}
		assertThat(STORES.received()).isEmpty();
	}

	/** The refresh token of the newest set, as the stub made it: read from what is ended later. */
	private String lastRefreshToken() throws Exception {
		get(STAFF_READ, "OMS_SESSION=" + only("oms:gw:session:sessions:*").replaceAll(".*:", ""));
		String access = sentToken(STORES.received().get(STORES.received().size() - 1));
		return "s3cret-refresh-" + access.replaceAll(".*-", "") + "\"";
	}

	/** Nobody received the cookie: the session is not left open. */
	@Test
	void aBrowserThatLeavesDuringASignInLeavesNoSession() throws Exception {
		CountDownLatch arrived = new CountDownLatch(1);
		AUTH.answerWith(only("sign-ins", exchange -> {
			arrived.countDown();
			StubService.pause(800);
			authWorks().handle(exchange);
		}, authWorks()));
		String body = "{\"username\":\"lan\",\"password\":\"s3cret-password\"}";
		sendAndReset("POST /auth/login HTTP/1.1\r\nHost: localhost\r\nOrigin: " + ORIGIN + "\r\nX-XSRF-TOKEN: x\r\n"
				+ "Cookie: XSRF-TOKEN=x\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
				+ "\r\n\r\n" + body, 300);
		assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();
		awaitSignOuts(1);
		assertThat(redis.keys("oms:gw:tokens:*")).isEmpty();
	}

	@Test
	void useKeepsASessionAliveWithOneWriteAMinute() throws Exception {
		String session = signIn();
		String key = only("oms:gw:session:sessions:*");
		redis.expire(key, Duration.ofSeconds(600));
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
		assertThat(redis.getExpire(key)).as("used less than a minute ago").isLessThanOrEqualTo(600);

		redis.opsForHash().put(key, "lastAccessedTime", "l" + (System.currentTimeMillis() - 120_000));
		assertThat(get("/auth/me", session).statusCode()).isEqualTo(200);
		assertThat(redis.getExpire(key)).isGreaterThan(1790);
	}
}
