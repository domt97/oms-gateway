package com.dotran.oms.gateway.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/** A service behind the gateway: records what it receives and answers with its name, or as the test says. */
public class StubService {

	/** {@code bodyBytes} is -1 when the body never ended properly. */
	public record Received(String method, String uri, Headers headers, long bodyBytes, String body) {
	}

	private final HttpServer server;
	private final List<Received> received = new CopyOnWriteArrayList<>();
	private final HttpHandler byName;
	private volatile HttpHandler handler;

	public StubService(String name) {
		byName = exchange -> answer(exchange, 200, name);
		handler = byName;
		try {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		server.setExecutor(Executors.newCachedThreadPool(task -> {
			Thread thread = new Thread(task, "stub-" + name);
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/", exchange -> {
			long bytes;
			String body = "";
			try {
				byte[] sent = exchange.getRequestBody().readAllBytes();
				bytes = sent.length;
				body = new String(sent, StandardCharsets.UTF_8);
			}
			catch (IOException truncated) {
				bytes = -1;
			}
			received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
					exchange.getRequestHeaders(), bytes, body));
			if (bytes < 0) {
				exchange.close();
				return;
			}
			handler.handle(exchange);
		});
		server.start();
	}

	public String url() {
		return "http://localhost:" + server.getAddress().getPort();
	}

	public List<Received> received() {
		return received;
	}

	public void answerWith(HttpHandler handler) {
		this.handler = handler;
	}

	public void reset() {
		received.clear();
		handler = byName;
	}

	public static void answer(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	public static void pause(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
