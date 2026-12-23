package com.dotran.oms.gateway.session;

import java.time.Duration;
import java.time.Instant;

/** A user's tokens as auth-service gave them, with the times they end by the gateway's clock. */
public record Tokens(String accessToken, Instant accessExpiresAt, String refreshToken, Instant refreshExpiresAt) {

	/** Lifetimes count from {@code asked}, when the call was sent, so they never end later than they really do. */
	public static Tokens of(String accessToken, long accessSeconds, String refreshToken, long refreshSeconds,
			Instant asked) {
		return new Tokens(accessToken, asked.plusSeconds(accessSeconds), refreshToken, asked.plusSeconds(refreshSeconds));
	}

	public Duration accessLeft() {
		return Duration.between(Instant.now(), accessExpiresAt);
	}

	@Override
	public String toString() {
		return "Tokens[redacted]";
	}
}
