package com.dotran.oms.gateway.error;

/** The {@code code} of the gateway's own errors: a contract with oms-web (workspace integration.md). */
public enum ErrorCode {
	BAD_REQUEST,
	VALIDATION,
	UNAUTHENTICATED,
	INVALID_CREDENTIALS,
	FORBIDDEN,
	CSRF_INVALID,
	NOT_FOUND,
	PAYLOAD_TOO_LARGE,
	UNSUPPORTED_MEDIA_TYPE,
	RATE_LIMITED,
	INTERNAL_ERROR,
	SERVICE_UNAVAILABLE,
	AUTH_UNAVAILABLE,
	GATEWAY_TIMEOUT
}
