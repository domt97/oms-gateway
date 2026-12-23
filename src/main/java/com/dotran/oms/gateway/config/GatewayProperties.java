package com.dotran.oms.gateway.config;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The gateway's own settings. A missing or weak one stops the startup; the message names the setting, never its value.
 *
 * @param allowedOrigins what a browser's {@code Origin} may be on a request that changes something
 * @param secureCookies {@code Secure} on every cookie; false only in the profile {@code localdev} (plain http)
 * @param trustedProxyHops how many proxies in front of the gateway append to {@code X-Forwarded-For}; 0 = none, the
 * socket's address counts
 * @param tokenKey 32 bytes in Base64: encrypts the tokens in Redis
 * @param limiterKey at least 32 bytes: hashes the addresses in Redis keys
 */
@ConfigurationProperties("oms.gateway")
public record GatewayProperties(List<String> allowedOrigins, boolean secureCookies, int trustedProxyHops,
		String tokenKey, String limiterKey, Session session, SignIn signIn, SignUp signUp, Auth auth, ServiceToken serviceToken) {

	/** @param idleTimeout a session without a request ends after this long */
	public record Session(Duration idleTimeout) {
	}

	/**
	 * @param perMinute sign-ins from one address per clock minute (BR-USR-10)
	 * @param refusalTime every refused sign-in is answered this long after auth-service was asked
	 * @param storeDeadline the time to store a new session, from auth-service's answer
	 */
	public record SignIn(int perMinute, Duration refusalTime, Duration storeDeadline) {
	}

	/** @param perHour sign-ups from one address per clock hour (BR-USR-10) */
	public record SignUp(int perHour) {
	}

	/** Each timeout is auth-service's own budget for that call + 2 s. */
	public record Auth(URI url, Duration signInTimeout, Duration refreshTimeout, Duration signOutTimeout,
			Duration signUpTimeout, Duration signOutEverywhereTimeout, Duration passwordTimeout) {
	}

	/** The gateway's own token for auth-service (client credentials). */
	public record ServiceToken(URI uri, String clientId, String clientSecret) {
		@Override
		public String toString() {
			return "ServiceToken[clientId=" + clientId + ", clientSecret=redacted]";
		}
	}

	public GatewayProperties {
		require(allowedOrigins != null && !allowedOrigins.isEmpty() && allowedOrigins.stream()
				.allMatch(origin -> origin.matches("https?://[a-z0-9.-]+(:[0-9]+)?")), "allowed-origins");
		require(trustedProxyHops >= 0, "trusted-proxy-hops");
		require(tokenKeyBytes(tokenKey) != null, "token-key (32 bytes in Base64)");
		require(limiterKey != null && limiterKey.getBytes(StandardCharsets.UTF_8).length >= 32,
				"limiter-key (at least 32 bytes)");
		require(serviceToken.clientSecret() != null && !serviceToken.clientSecret().isBlank()
				// What Spring Boot binds when the variable is not set.
				&& !serviceToken.clientSecret().contains("${"),
				"service-token.client-secret");
	}

	public byte[] tokenKeyBytes() {
		return tokenKeyBytes(tokenKey);
	}

	private static byte[] tokenKeyBytes(String key) {
		try {
			byte[] bytes = Base64.getDecoder().decode(key == null ? "" : key);
			return bytes.length == 32 ? bytes : null;
		}
		catch (IllegalArgumentException e) {
			return null;
		}
	}

	private static void require(boolean valid, String setting) {
		if (!valid) {
			throw new IllegalArgumentException("Missing or invalid setting: oms.gateway." + setting);
		}
	}

	@Override
	public String toString() {
		return "GatewayProperties[redacted]";
	}
}
