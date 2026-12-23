package com.dotran.oms.gateway.edge;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;

/** The id of one request: kept from the browser when well formed, else a new UUID (same rule as oms-core). */
public final class RequestId {

	public static final String HEADER = "X-Request-Id";

	/** Key in the MDC, in the Reactor context and (prefixed) in the exchange. */
	public static final String KEY = "requestId";

	private static final String ATTRIBUTE = RequestId.class.getName();
	private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	private RequestId() {
	}

	/** The exchange's id, resolved on first use. */
	public static String of(ServerWebExchange exchange) {
		return (String) exchange.getAttributes()
				.computeIfAbsent(ATTRIBUTE, key -> resolve(exchange.getRequest().getHeaders()));
	}

	static String resolve(HttpHeaders headers) {
		List<String> sent = headers.getOrEmpty(HEADER);
		if (sent.size() == 1 && sent.get(0) != null && VALID.matcher(sent.get(0)).matches()) {
			return sent.get(0);
		}
		return generate();
	}

	public static String generate() {
		// Not UUID.randomUUID(): it reads the operating system's random source, a blocking call on a Netty thread. The id
		// correlates log lines and is no secret.
		ThreadLocalRandom random = ThreadLocalRandom.current();
		long high = random.nextLong() & 0xffffffffffff0fffL | 0x4000L;
		long low = random.nextLong() & 0x3fffffffffffffffL | 0x8000000000000000L;
		return new UUID(high, low).toString();
	}
}
