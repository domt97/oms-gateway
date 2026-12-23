package com.dotran.oms.gateway.auth;

import java.time.Instant;

import com.dotran.oms.gateway.session.Tokens;

import tools.jackson.databind.JsonNode;

/** An answer of auth-service, always read by status and {@code code} together. {@code body} is never null. */
public record AuthAnswer(int status, String code, Long retryAfter, JsonNode body) {

	public boolean is(int status, String code) {
		return this.status == status && code.equals(this.code);
	}

	/** A text field of the body, or null. */
	public String text(String field) {
		JsonNode value = body.path(field);
		return value.isString() && !value.stringValue().isEmpty() ? value.stringValue() : null;
	}

	/** The tokens in the body, or null when any part is missing. */
	public Tokens tokens(Instant asked) {
		String access = text("accessToken");
		String refresh = text("refreshToken");
		long accessSeconds = body.path("accessExpiresIn").asLong(0);
		long refreshSeconds = body.path("refreshExpiresIn").asLong(0);
		return access == null || refresh == null || accessSeconds <= 0 || refreshSeconds <= 0 ? null
				: Tokens.of(access, accessSeconds, refresh, refreshSeconds, asked);
	}

	@Override
	public String toString() {
		return "AuthAnswer[status=" + status + ", code=" + code + "]";
	}
}
