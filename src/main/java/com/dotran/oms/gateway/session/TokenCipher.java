package com.dotran.oms.gateway.session;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.config.GatewayProperties;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** AES-256-GCM for the tokens in Redis, bound to the id of their set: a value copied to another key does not open. */
@Component
class TokenCipher {

	/** The stored value does not open: another key, or not written by the gateway. */
	static class UnreadableException extends RuntimeException {
		UnreadableException() {
			super("Stored tokens cannot be read", null, false, false);
		}
	}

	private static final int IV_BYTES = 12;
	private static final int TAG_BITS = 128;

	private final SecretKeySpec key;
	private final JsonMapper json;
	private final SecureRandom random = new SecureRandom();

	TokenCipher(GatewayProperties properties, JsonMapper json) {
		this.key = new SecretKeySpec(properties.tokenKeyBytes(), "AES");
		this.json = json;
		// Loads the JDK's crypto classes now, not on the first request's Netty thread.
		open("warm-up", seal("warm-up", new Tokens("a", Instant.EPOCH, "r", Instant.EPOCH)));
	}

	/** Reads the system's random source: never on a Netty thread. */
	String seal(String setId, Tokens tokens) {
		byte[] iv = new byte[IV_BYTES];
		random.nextBytes(iv);
		byte[] plain = json.writeValueAsBytes(json.createObjectNode().put("a", tokens.accessToken())
				.put("ae", tokens.accessExpiresAt().toEpochMilli()).put("r", tokens.refreshToken())
				.put("re", tokens.refreshExpiresAt().toEpochMilli()));
		try {
			byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, setId).doFinal(plain);
			return Base64.getEncoder()
					.encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("AES-GCM is unavailable", e);
		}
	}

	Tokens open(String setId, String stored) {
		try {
			byte[] bytes = Base64.getDecoder().decode(stored);
			ByteBuffer in = ByteBuffer.wrap(bytes);
			byte[] iv = new byte[IV_BYTES];
			in.get(iv);
			byte[] sealed = new byte[in.remaining()];
			in.get(sealed);
			JsonNode node = json.readTree(cipher(Cipher.DECRYPT_MODE, iv, setId).doFinal(sealed));
			return new Tokens(node.get("a").stringValue(), Instant.ofEpochMilli(node.get("ae").longValue()),
					node.get("r").stringValue(), Instant.ofEpochMilli(node.get("re").longValue()));
		}
		catch (GeneralSecurityException | JacksonException | IllegalArgumentException | NullPointerException
				| java.nio.BufferUnderflowException e) {
			throw new UnreadableException();
		}
	}

	private Cipher cipher(int mode, byte[] iv, String setId) throws GeneralSecurityException {
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
		cipher.updateAAD(setId.getBytes(StandardCharsets.UTF_8));
		return cipher;
	}
}
