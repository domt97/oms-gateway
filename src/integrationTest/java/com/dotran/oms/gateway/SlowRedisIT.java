package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/** Redis answers, but slowly: too slow to store a session in time, which must not show that the password was right. */
class SlowRedisIT extends SessionIT {

	/** Passes bytes on to Redis, each piece after {@link #delay} ms. */
	private static final ServerSocket PROXY = open();
	private static volatile long delay;

	@DynamicPropertySource
	static void slowRedis(DynamicPropertyRegistry registry) {
		registry.add("spring.data.redis.host", () -> "localhost");
		registry.add("spring.data.redis.port", PROXY::getLocalPort);
	}

	@Test
	void aRightAndAWrongPasswordAreRefusedAtTheSameTime() throws Exception {
		delay = 150;
		try {
			Duration right = refused();
			awaitSignOuts(1);
			AUTH.answerWith(only("sign-ins", error(401, "INVALID_CREDENTIALS"), authWorks()));
			Duration wrong = refused();
			assertThat(right.minus(wrong).abs()).isLessThan(Duration.ofMillis(100));
		}
		finally {
			delay = 0;
		}
	}

	private Duration refused() throws Exception {
		long start = System.nanoTime();
		assertError(send(login("lan", "s3cret-password")), 401, "INVALID_CREDENTIALS");
		Duration took = took(start);
		assertThat(took).isBetween(Duration.ofMillis(1140), Duration.ofMillis(1700));
		return took;
	}

	private static ServerSocket open() {
		try {
			ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
			thread(() -> {
				while (true) {
					Socket client = server.accept();
					Socket redis = new Socket(REDIS.getHost(), REDIS.getMappedPort(6379));
					client.setTcpNoDelay(true);
					redis.setTcpNoDelay(true);
					thread(() -> copy(client.getInputStream(), redis.getOutputStream(), true));
					thread(() -> copy(redis.getInputStream(), client.getOutputStream(), false));
				}
			});
			return server;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void copy(InputStream from, OutputStream to, boolean slowly) throws IOException {
		byte[] buffer = new byte[65536];
		for (int read; (read = from.read(buffer)) >= 0;) {
			if (slowly && delay > 0) {
				StubService.pause(delay);
			}
			to.write(buffer, 0, read);
			to.flush();
		}
	}

	private interface Work {
		void run() throws IOException;
	}

	private static void thread(Work work) {
		Thread thread = new Thread(() -> {
			try {
				work.run();
			}
			catch (IOException closed) {
				// the test JVM ends, or Lettuce closed the connection
			}
		}, "slow-redis");
		thread.setDaemon(true);
		thread.start();
	}
}
