package com.dotran.oms.gateway.error;

/**
 * The answer broke off after its headers were sent. Replaces the original error, without it as a cause: Spring's
 * {@code DisconnectedClientHelper} takes a "connection reset" from a service for the browser's own disconnect and would
 * end the response normally, so a truncated chunked answer could look complete.
 */
class ResponseCutOffException extends RuntimeException {

	ResponseCutOffException() {
		super("Response cut off", null, false, false);
	}
}
