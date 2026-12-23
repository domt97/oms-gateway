package com.dotran.oms.gateway.error;

import java.io.IOException;

import org.springframework.web.server.ServerWebExchange;

import reactor.netty.channel.AbortedException;

/**
 * Marks a request whose body broke off because the browser went away. The failure comes back through the call to the
 * service and would look like the service's own.
 */
public final class ClientGone {

	private static final String ATTRIBUTE = ClientGone.class.getName();

	private ClientGone() {
	}

	/** Only a broken connection counts: any other failure to read the body is a bug, and must stay a 500. */
	public static void markIfDisconnected(ServerWebExchange exchange, Throwable bodyError) {
		if (bodyError instanceof IOException || bodyError instanceof AbortedException) {
			exchange.getAttributes().put(ATTRIBUTE, Boolean.TRUE);
		}
	}

	public static boolean happenedOn(ServerWebExchange exchange) {
		return exchange.getAttribute(ATTRIBUTE) != null;
	}
}
