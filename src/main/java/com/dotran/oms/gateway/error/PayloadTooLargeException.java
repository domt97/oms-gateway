package com.dotran.oms.gateway.error;

import org.springframework.web.server.ServerWebExchange;

/**
 * The request body passed the limit. Also marked on the exchange: the exception travels through the outbound client,
 * which may report its own failure instead.
 */
public class PayloadTooLargeException extends RuntimeException {

	private static final String ATTRIBUTE = PayloadTooLargeException.class.getName();

	private PayloadTooLargeException() {
		super("Request body too large", null, false, false);
	}

	public static PayloadTooLargeException on(ServerWebExchange exchange) {
		exchange.getAttributes().put(ATTRIBUTE, Boolean.TRUE);
		return new PayloadTooLargeException();
	}

	static boolean happenedOn(ServerWebExchange exchange) {
		return exchange.getAttribute(ATTRIBUTE) != null;
	}
}
