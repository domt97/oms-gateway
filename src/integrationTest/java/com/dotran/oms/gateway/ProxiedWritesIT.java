package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;

import com.dotran.oms.gateway.support.EdgeIT;
import com.dotran.oms.gateway.support.StubService;

/**
 * The routes behind the session, without one: this test alone opens {@code /v1/**} to check the import's
 * timeout, the body limit and that a write is never sent twice.
 */
@Import(ProxiedWritesIT.EverythingOpen.class)
class ProxiedWritesIT extends EdgeIT {

	private static final String IMPORT = "/v1/store/merchants/m1/stores/s1/products/import";
	private static final String WRITE = "/v1/order/merchants/m1/stores/s1/orders/o1/accept";
	private static final String RESETTING = "/v1/inventory/resetting/i1";
	private static final String DOWN = "/v1/inventory/down/i1";
	private static final String REFUSING = "/v1/customer/refusing";
	private static final int LIMIT = 1024 * 1024;

	private static final AtomicInteger RESET_REQUESTS = new AtomicInteger();

	@TestConfiguration
	static class EverythingOpen {

		@Bean
		@Order(0)
		SecurityWebFilterChain open(ServerHttpSecurity http) {
			return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/v1/**"))
					.authorizeExchange(all -> all.anyExchange().permitAll())
					.csrf(ServerHttpSecurity.CsrfSpec::disable).build();
		}

		@Bean
		RouteLocator resetting(RouteLocatorBuilder routes) throws Exception {
			String uri = resettingService();
			String refusing = refusingService();
			String nobody;
			try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
				nobody = "http://localhost:" + closed.getLocalPort();
			}
			return routes.routes().route("down", r -> r.order(-1).path(DOWN).uri(nobody))
					.route("refusing", r -> r.order(-1).path(REFUSING).uri(refusing))
					.route("resetting", r -> r.order(-1).path(RESETTING).uri(uri)).build();
		}
	}

	/** Reads the whole request, then resets the connection. */
	private static String resettingService() throws Exception {
		ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		Thread thread = new Thread(() -> {
			while (true) {
				try (Socket socket = server.accept()) {
					InputStream in = socket.getInputStream();
					byte[] buffer = new byte[8192];
					StringBuilder got = new StringBuilder();
					while (!got.toString().contains("the-end")) {
						int n = in.read(buffer);
						if (n < 0) {
							break;
						}
						got.append(new String(buffer, 0, n));
					}
					RESET_REQUESTS.incrementAndGet();
					if (got.toString().contains("half-an-answer")) {
						socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
								+ "4\r\nhalf\r\n").getBytes());
						socket.getOutputStream().flush();
						StubService.pause(300);
					}
					socket.setSoLinger(true, 0);
				}
				catch (Exception e) {
					return;
				}
			}
		}, "resetting-service");
		thread.setDaemon(true);
		thread.start();
		return "http://localhost:" + server.getLocalPort();
	}

	/** A service that answers before it reads the body, as customer-service with a body over its 4 KB limit. */
	private static String refusingService() throws Exception {
		ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		Thread thread = new Thread(() -> {
			while (true) {
				try {
					Socket socket = server.accept();
					Thread one = new Thread(() -> refuse(socket), "refusing-service-connection");
					one.setDaemon(true);
					one.start();
				}
				catch (IOException e) {
					return;
				}
			}
		}, "refusing-service");
		thread.setDaemon(true);
		thread.start();
		return "http://localhost:" + server.getLocalPort();
	}

	private static void refuse(Socket accepted) {
		try (Socket socket = accepted) {
			InputStream in = socket.getInputStream();
			StringBuilder headers = new StringBuilder();
			while (!headers.toString().endsWith("\r\n\r\n")) {
				int next = in.read();
				if (next < 0) {
					return;
				}
				headers.append((char) next);
			}
			socket.getOutputStream().write(("HTTP/1.1 413 Payload Too Large\r\nContent-Type: application/json\r\n"
					+ "Content-Length: 23\r\n\r\n{\"code\":\"FROM_SERVICE\"}").getBytes());
			socket.getOutputStream().flush();
			StubService.pause(300);
			socket.setSoTimeout(1000);
			in.transferTo(OutputStream.nullOutputStream());
		}
		catch (IOException e) {
			// the gateway closed it
		}
	}

	@Test
	void aRefusalBeforeTheBodyIsReadReachesTheBrowser() throws Exception {
		byte[] body = new byte[LIMIT - 1];
		for (var sent : new java.net.http.HttpRequest.BodyPublisher[] {BodyPublishers.ofByteArray(body), chunked(body)}) {
			HttpResponse<String> response = send(request(REFUSING).PUT(sent));
			assertThat(response.statusCode()).as(response.body()).isEqualTo(413);
			assertThat(response.body()).contains("FROM_SERVICE");
		}
	}

	@Test
	void theImportHasMoreTimeThanOtherRoutes() throws Exception {
		STORES.answerWith(exchange -> {
			StubService.pause(2800);
			StubService.answer(exchange, 200, "imported");
		});

		assertThat(send(request(IMPORT).POST(BodyPublishers.ofString("{}"))).body()).isEqualTo("imported");
		assertError(send(request(IMPORT + "-uploads").POST(BodyPublishers.ofString("{}"))), 504, "GATEWAY_TIMEOUT");
	}

	@Test
	void aBodyOfExactlyTheLimitPasses() throws Exception {
		byte[] body = new byte[LIMIT];
		assertThat(send(request(WRITE).POST(BodyPublishers.ofByteArray(body))).statusCode()).isEqualTo(200);
		assertThat(send(request(WRITE).POST(chunked(body))).statusCode()).isEqualTo(200);
		assertThat(ORDERS.received()).extracting(StubService.Received::bodyBytes)
				.containsExactly((long) LIMIT, (long) LIMIT);
	}

	@Test
	void aDeclaredBodyOverTheLimitIsRefusedBeforeItIsSent() throws Exception {
		// Only the headers: the answer comes without waiting for the body.
		try (Socket socket = new Socket("localhost", port)) {
			socket.setSoTimeout(5000);
			OutputStream out = socket.getOutputStream();
			out.write(("POST " + WRITE + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + (LIMIT + 1)
					+ "\r\n\r\n").getBytes());
			out.flush();
			byte[] start = socket.getInputStream().readNBytes(12);
			assertThat(new String(start)).isEqualTo("HTTP/1.1 413");
		}
		assertThat(ORDERS.received()).isEmpty();
	}

	@Test
	void aChunkedBodyOverTheLimitIs413AndTheServiceGetsNoCompleteRequest() throws Exception {
		HttpResponse<String> response = send(request(WRITE).POST(chunked(new byte[LIMIT + 1])));

		assertError(response, 413, "PAYLOAD_TOO_LARGE");
		StubService.pause(300);
		assertThat(ORDERS.received()).allSatisfy(got -> assertThat(got.bodyBytes()).isEqualTo(-1));
	}

	@Test
	void aWriteWhoseAnswerIsLostIsNotSentAgain() throws Exception {
		RESET_REQUESTS.set(0);

		HttpResponse<String> response = send(request(RESETTING).POST(BodyPublishers.ofString("the-end")));

		assertError(response, 503, "SERVICE_UNAVAILABLE");
		StubService.pause(300);
		assertThat(RESET_REQUESTS).hasValue(1);
	}

	@Test
	void aServiceThatRefusesTheConnectionIs503() throws Exception {
		assertError(send(request(DOWN).POST(BodyPublishers.ofString("{}"))), 503, "SERVICE_UNAVAILABLE");
	}

	@Test
	void anAnswerTheServiceBreaksOffNeverLooksComplete() {
		// Spring takes "connection reset" for the browser's own disconnect and would end the chunked answer normally.
		assertThatThrownBy(() -> send(request(RESETTING).POST(BodyPublishers.ofString("half-an-answer the-end"))))
				.isInstanceOf(IOException.class);
	}

	private static java.net.http.HttpRequest.BodyPublisher chunked(byte[] body) {
		return BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body));
	}
}
