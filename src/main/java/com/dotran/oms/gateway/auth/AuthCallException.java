package com.dotran.oms.gateway.auth;

/** auth-service gave no answer the gateway can act on. */
public class AuthCallException extends RuntimeException {

	public enum Reason {
		/** The request never left the gateway. */
		NOT_SENT,
		/** auth-service refused the gateway's own token: nothing was done. */
		TOKEN_REFUSED,
		/** Sent, but no usable answer: it may have been done. */
		UNKNOWN
	}

	private final Reason reason;

	AuthCallException(Reason reason) {
		super("auth-service call failed: " + reason, null, false, false);
		this.reason = reason;
	}

	public Reason reason() {
		return reason;
	}
}
