package com.dotran.oms.gateway.error;

/** The {@code code} of the gateway's own errors: a contract with oms-web (workspace integration.md). */
public enum ErrorCode {
	BAD_REQUEST,
	UNAUTHENTICATED,
	FORBIDDEN,
	NOT_FOUND,
	PAYLOAD_TOO_LARGE,
	INTERNAL_ERROR,
	SERVICE_UNAVAILABLE,
	GATEWAY_TIMEOUT
}
