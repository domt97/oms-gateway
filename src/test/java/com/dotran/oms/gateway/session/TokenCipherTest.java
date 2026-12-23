package com.dotran.oms.gateway.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dotran.oms.gateway.config.GatewayProperties;

import tools.jackson.databind.json.JsonMapper;

class TokenCipherTest {

	private static final Tokens TOKENS = new Tokens("s3cret-access", Instant.ofEpochMilli(1_000), "s3cret-refresh",
			Instant.ofEpochMilli(2_000));

	private final TokenCipher cipher = cipher("0123456789abcdef0123456789abcdef");

	@Test
	void opensWhatItSealedAndNeverSealsTheSameTwice() {
		String sealed = cipher.seal("set-1", TOKENS);
		assertThat(cipher.open("set-1", sealed)).isEqualTo(TOKENS);
		assertThat(new String(Base64.getDecoder().decode(sealed), java.nio.charset.StandardCharsets.ISO_8859_1))
				.doesNotContain("s3cret");
		assertThat(cipher.seal("set-1", TOKENS)).isNotEqualTo(sealed);
	}

	@Test
	void aValueOfAnotherSetAnotherKeyOrChangedDoesNotOpen() {
		String sealed = cipher.seal("set-1", TOKENS);
		byte[] changed = Base64.getDecoder().decode(sealed);
		changed[changed.length - 1] ^= 1;

		assertUnreadable(cipher, "set-2", sealed);
		assertUnreadable(cipher("another-key-another-key-another-"), "set-1", sealed);
		assertUnreadable(cipher, "set-1", Base64.getEncoder().encodeToString(changed));
		assertUnreadable(cipher, "set-1", "AAAA");
		assertUnreadable(cipher, "set-1", "not base64 !");
	}

	private static void assertUnreadable(TokenCipher cipher, String setId, String stored) {
		assertThatThrownBy(() -> cipher.open(setId, stored)).isInstanceOf(TokenCipher.UnreadableException.class)
				.hasNoCause();
	}

	private static TokenCipher cipher(String key) {
		return new TokenCipher(new GatewayProperties(List.of("https://a.b"), true, 0,
				Base64.getEncoder().encodeToString(key.getBytes()), "0123456789012345678901234567890123", null, null, null, null,
				new GatewayProperties.ServiceToken(URI.create("http://x"), "oms-gateway", "s")), JsonMapper.builder().build());
	}
}
