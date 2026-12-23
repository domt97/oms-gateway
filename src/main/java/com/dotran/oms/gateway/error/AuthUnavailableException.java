package com.dotran.oms.gateway.error;

/**
 * Whether the user is signed in cannot be told now (Redis, auth-service or the service token is missing): 503
 * {@code AUTH_UNAVAILABLE}, never a 401, which would send the user to a sign-in that needs the same parts.
 */
public class AuthUnavailableException extends RuntimeException {

	/** The gateway's usual wait before a retry. */
	public static final int RETRY_AFTER_SECONDS = 5;

	private final long retryAfterSeconds;

	public AuthUnavailableException() {
		this(RETRY_AFTER_SECONDS);
	}

	public AuthUnavailableException(long retryAfterSeconds) {
		super("Authentication unavailable", null, false, false);
		this.retryAfterSeconds = retryAfterSeconds;
	}

	public long retryAfterSeconds() {
		return retryAfterSeconds;
	}
}
