package com.dotran.oms.gateway.limit;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.config.GatewayProperties;

/**
 * Finds the client's address: the socket's, or behind the known proxies the entry of {@code X-Forwarded-For} that the
 * outermost of them wrote. What a client puts into that header itself stands further left and is never read.
 *
 * <p>Not Spring Cloud Gateway's {@code XForwardedRemoteAddressResolver}: it looks a name in the header up in DNS, on the
 * Netty thread, and takes the proxy's own address, which all clients share, when the header is missing or repeated.
 */
@Component
public class ClientAddresses {

	private final int hops;

	public ClientAddresses(GatewayProperties properties) {
		this.hops = properties.trustedProxyHops();
	}

	/** Null when it is unknown or no address. */
	public ClientAddress of(ServerWebExchange exchange) {
		if (hops > 0) {
			return ClientAddress.parse(forwarded(exchange.getRequest().getHeaders().getOrEmpty("X-Forwarded-For"), hops));
		}
		InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
		if (remote == null || remote.getAddress() == null) {
			return null;
		}
		String text = remote.getAddress().getHostAddress();
		int zone = text.indexOf('%');
		return ClientAddress.parse(zone < 0 ? text : text.substring(0, zone));
	}

	/** Repeated headers are one list, in order. Null with fewer entries than proxies: one of them wrote none. */
	static String forwarded(List<String> headers, int hops) {
		List<String> entries = headers.stream().filter(line -> line != null)
				.flatMap(line -> Arrays.stream(line.split(",", -1))).map(String::trim).toList();
		return entries.size() < hops ? null : entries.get(entries.size() - hops);
	}
}
