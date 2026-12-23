package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/** BR-USR-10 behind one trusted proxy, with a limit of 3. */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {"GATEWAY_TRUSTED_PROXY_HOPS=1", "oms.gateway.sign-in.per-minute=3",
		"oms.gateway.sign-up.per-hour=3"})
class AddressLimitIT extends SessionIT {

	private HttpResponse<String> loginFrom(String forwardedFor) throws Exception {
		return send(login("lan", "s3cret-password").header("X-Forwarded-For", forwardedFor));
	}

	/** So that a test's sign-ins fall into one clock minute. */
	private static void awaitRoomInThisMinute() {
		long left = 60_000 - System.currentTimeMillis() % 60_000;
		if (left < 8_000) {
			StubService.pause(left + 50);
		}
	}

	@Test
	void eachAddressHasItsOwnCountWhichNoHeaderOfTheClientChanges(CapturedOutput output) throws Exception {
		awaitRoomInThisMinute();
		for (int i = 0; i < 3; i++) {
			assertThat(loginFrom("9.9.9." + i + ", 203.0.113.7").statusCode()).isEqualTo(200);
		}
		HttpResponse<String> refused = loginFrom("8.8.8.8, 203.0.113.7");
		assertError(refused, 429, "RATE_LIMITED");
		assertThat(Integer.parseInt(refused.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 60);
		assertThat(loginFrom("203.0.113.7").statusCode()).isEqualTo(429);
		assertThat(loginFrom("203.0.113.8").statusCode()).isEqualTo(200);
		assertThat(asked("sign-ins")).hasSize(4).first()
				.satisfies(call -> assertThat(call.headers().get("X-Oms-Client-Ip")).containsExactly("203.0.113.7"));
		StubService.pause(300);
		// Audited once per window; the address nowhere else.
		assertThat(output.getAll().lines().filter(line -> line.contains("203.0.113."))).singleElement().asString()
				.contains("oms.gateway.audit", "event=SIGN_IN_FAILED reason=ADDRESS_LIMIT clientIp=203.0.113.7");
		assertThat(output.getAll()).contains("Address limit reached: limit=signin");
	}

	@Test
	void signUpsHaveALimitOfTheirOwnThatCountsRefusalsToo(CapturedOutput output) throws Exception {
		long left = 3_600_000 - System.currentTimeMillis() % 3_600_000;
		if (left < 8_000) {
			StubService.pause(left + 50); // one clock hour for the whole test
		}
		AUTH.answerWith(only("users", error(409, "HANDLE_TAKEN"), authWorks()));
		for (int i = 0; i < 3; i++) {
			assertThat(signUpFrom("203.0.113.20").statusCode()).isEqualTo(409);
		}
		HttpResponse<String> refused = signUpFrom("203.0.113.20");
		assertError(refused, 429, "RATE_LIMITED");
		assertThat(Integer.parseInt(refused.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 3600);
		assertThat(signUpFrom("203.0.113.20").statusCode()).isEqualTo(429);
		assertThat(asked("users")).hasSize(3);
		assertThat(signUpFrom("203.0.113.21").statusCode()).isEqualTo(409);
		assertThat(loginFrom("203.0.113.20").statusCode()).isEqualTo(200);
		assertError(signUpFrom("unknown"), 503, "AUTH_UNAVAILABLE");
		StubService.pause(300);
		assertThat(output.getAll().lines().filter(line -> line.contains("203.0.113.2"))).singleElement().asString()
				.contains("oms.gateway.audit", "event=SIGN_UP_REFUSED reason=ADDRESS_LIMIT clientIp=203.0.113.20");
	}

	private HttpResponse<String> signUpFrom(String forwardedFor) throws Exception {
		return send(post("/auth/sign-up", "{\"username\":\"lan\",\"password\":\"s3cret-password\"}")
				.header("X-Forwarded-For", forwardedFor));
	}

	@Test
	void oneIpv6SubscriberIsOneAddress() throws Exception {
		awaitRoomInThisMinute();
		for (int i = 1; i <= 3; i++) {
			assertThat(loginFrom("2001:db8:1:2::" + i).statusCode()).isEqualTo(200);
		}
		assertThat(loginFrom("2001:db8:1:2:ffff::1").statusCode()).isEqualTo(429);
		assertThat(loginFrom("2001:db8:1:3::1").statusCode()).isEqualTo(200);
	}

	@Test
	void refusedByCsrfIsNotCountedAndEverythingAfterItIs() throws Exception {
		awaitRoomInThisMinute();
		for (int i = 0; i < 5; i++) {
			assertThat(send(login("lan", "x").setHeader("Origin", "https://evil.example")
					.header("X-Forwarded-For", "203.0.113.9")).statusCode()).isEqualTo(403);
		}
		assertThat(redis.keys("oms:gw:limit:*")).isEmpty();
		IntStream.range(0, 3).forEach(i -> {
			try {
				assertThat(send(post("/auth/login", "{").header("X-Forwarded-For", "203.0.113.9")).statusCode()).isEqualTo(400);
			}
			catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});
		assertThat(loginFrom("203.0.113.9").statusCode()).isEqualTo(429);
	}

	@Test
	void anAddressThatIsNoneIsRefused() throws Exception {
		for (String wrong : new String[] {"unknown", "203.0.113.7:4711", "[2001:db8::1]", "localhost", "203.0.113.7,", "a".repeat(60)}) {
			assertError(loginFrom(wrong), 503, "AUTH_UNAVAILABLE");
		}
		assertError(send(login("lan", "s3cret-password")), 503, "AUTH_UNAVAILABLE"); // the proxy wrote nothing
		assertThat(asked("sign-ins")).isEmpty();
	}
}
