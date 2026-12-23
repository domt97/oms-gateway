package com.dotran.oms.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.HttpCookie;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

import com.sun.net.httpserver.HttpHandler;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/** The gateway with a real Redis, and stubs for auth-service and the identity provider's token endpoint. */
public abstract class SessionIT extends EdgeIT {

	protected static final String ORIGIN = "http://localhost:5173";
	protected static final String USER = "11111111-2222-3333-4444-555555555555";
	protected static final String STAFF_READ = "/v1/store/me/memberships";

	protected static final StubService AUTH = new StubService("auth");
	protected static final StubService KEYCLOAK = new StubService("keycloak");

	@SuppressWarnings("resource") // one for the whole test JVM; Testcontainers removes it
	protected static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

	private static final AtomicInteger TOKENS = new AtomicInteger();

	static {
		REDIS.start();
		KEYCLOAK.answerWith(serviceTokens());
	}

	protected static HttpHandler serviceTokens() {
		return exchange -> {
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			StubService.answer(exchange, 200, "{\"access_token\":\"s3cret-service-token\",\"expires_in\":300}");
		};
	}

	@Autowired
	protected StringRedisTemplate redis;

	@Autowired
	protected CircuitBreakerRegistry breakers;

	/** How long the access token of the next sign-in lasts. */
	protected volatile int accessSeconds;

	@DynamicPropertySource
	static void sessionServices(DynamicPropertyRegistry registry) {
		registry.add("REDIS_HOST", REDIS::getHost);
		registry.add("REDIS_PORT", () -> REDIS.getMappedPort(6379));
		registry.add("AUTH_SERVICE_URL", AUTH::url);
		registry.add("KEYCLOAK_BASE_URL", KEYCLOAK::url);
	}

	@BeforeEach
	void resetSessions() {
		AUTH.reset();
		breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset); // another test's failures
		accessSeconds = 300;
		AUTH.answerWith(authWorks());
		redis.getConnectionFactory().getConnection().serverCommands().flushDb();
		awaitReady();
	}

	/** The first service token and the first Redis connection come from the scheduler. */
	private void awaitReady() {
		boolean ready = false;
		for (int i = 0; i < 50 && !ready; i++) {
			try {
				redis.getConnectionFactory().getConnection().serverCommands().flushDb(); // the limits
				ready = send(login("ready", "ready").header("X-Forwarded-For", "127.0.0.1")).statusCode() == 200;
			}
			catch (Exception e) {
				throw new IllegalStateException(e);
			}
			if (!ready) {
				StubService.pause(100);
			}
		}
		assertThat(ready).as("signs in within 5 s of the start").isTrue();
		redis.getConnectionFactory().getConnection().serverCommands().flushDb();
		AUTH.received().clear();
	}

	/** auth-service as it should be: new tokens every time. */
	protected HttpHandler authWorks() {
		return exchange -> {
			String path = exchange.getRequestURI().getPath();
			if (path.endsWith("/sign-ins")) {
				StubService.answer(exchange, 200, tokens(USER, accessSeconds, true));
			}
			else if (path.endsWith("/refreshes")) {
				StubService.answer(exchange, 200, tokens(USER, 300, false));
			}
			else if (path.endsWith("/users")) {
				StubService.answer(exchange, 201, "{\"userId\":\"" + USER + "\"}");
			}
			else if (path.endsWith("/password")) {
				StubService.answer(exchange, 200, passwordChanged(true));
			}
			else {
				StubService.answer(exchange, 204, "");
			}
		};
	}

	protected static HttpHandler only(String operation, HttpHandler special, HttpHandler otherwise) {
		return exchange -> (exchange.getRequestURI().getPath().endsWith("/" + operation) ? special : otherwise)
				.handle(exchange);
	}

	protected static HttpHandler error(int status, String code) {
		return exchange -> StubService.answer(exchange, status, "{\"status\":" + status + ",\"error\":\"x\""
				+ (code == null ? "" : ",\"code\":\"" + code + "\"") + "}");
	}

	protected static String tokens(String userId, int accessSeconds, boolean signIn) {
		int n = TOKENS.incrementAndGet();
		return "{\"userId\":\"" + userId + "\"," + (signIn ? "\"displayName\":\"lan.nguyen\"," : "")
				+ "\"accessToken\":\"s3cret-access-" + n + "\",\"accessExpiresIn\":" + accessSeconds
				+ ",\"refreshToken\":\"s3cret-refresh-" + n + "\",\"refreshExpiresIn\":2100}";
	}

	protected static String passwordChanged(boolean others) {
		return "{\"outcome\":\"CHANGED\",\"otherSessionsSignedOut\":" + others + ","
				+ tokens(USER, 300, false).replace("\"userId\":\"" + USER + "\",", "").substring(1);
	}

	protected HttpRequest.Builder changePassword(String session) {
		return post("/auth/password", "{\"currentPassword\":\"s3cret-password\",\"newPassword\":\"s3cret-new-password\"}",
				session);
	}

	protected List<StubService.Received> asked(String operation) {
		return AUTH.received().stream().filter(call -> call.uri().equals("/internal/v1/auth/" + operation)).toList();
	}

	/** Sign-outs run after the answer. */
	protected void awaitSignOuts(int count) {
		await(() -> asked("sign-outs").size() >= count);
		assertThat(asked("sign-outs")).hasSize(count);
	}

	protected static void await(java.util.function.BooleanSupplier done) {
		for (int i = 0; i < 100 && !done.getAsBoolean(); i++) {
			StubService.pause(50);
		}
		assertThat(done.getAsBoolean()).as("within 5 s").isTrue();
	}

	/** A POST as oms-web sends it: Origin, and the CSRF token in cookie and header. */
	protected HttpRequest.Builder post(String path, String body, String... cookies) {
		String xsrf = UUID.randomUUID().toString();
		String all = "XSRF-TOKEN=" + xsrf + (cookies.length == 0 ? "" : "; " + String.join("; ", cookies));
		return request(path).header("Origin", ORIGIN).header("X-XSRF-TOKEN", xsrf).header("Cookie", all)
				.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
	}

	protected HttpRequest.Builder login(String username, String password, String... cookies) {
		return post("/auth/login", "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}", cookies);
	}

	/** Signs in and answers the session as a {@code Cookie} value. */
	protected String signIn(String... cookies) throws Exception {
		HttpResponse<String> response = send(login("lan.nguyen", "s3cret-password", cookies));
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return "OMS_SESSION=" + cookies(response).get("OMS_SESSION").getValue();
	}

	protected HttpResponse<String> get(String path, String cookie) throws Exception {
		return send(request(path).header("Cookie", cookie).GET());
	}

	protected static Map<String, HttpCookie> cookies(HttpResponse<?> response) {
		Map<String, HttpCookie> cookies = new TreeMap<>();
		for (String header : response.headers().allValues("Set-Cookie")) {
			HttpCookie cookie = HttpCookie.parse(header).get(0);
			assertThat(cookies.put(cookie.getName(), cookie)).as("one cookie of each name").isNull();
		}
		return cookies;
	}

	protected static String sentToken(StubService.Received call) {
		return call.headers().getFirst("Authorization");
	}

	protected String only(String pattern) {
		assertThat(redis.keys(pattern)).hasSize(1);
		return redis.keys(pattern).iterator().next();
	}

	protected static Duration took(long startNanos) {
		return Duration.ofNanos(System.nanoTime() - startNanos);
	}
}
