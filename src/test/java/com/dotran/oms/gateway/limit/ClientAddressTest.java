package com.dotran.oms.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** The grammar auth-service accepts in {@code X-Oms-Client-Ip} (its {@code ClientIp}). */
class ClientAddressTest {

	@ParameterizedTest
	@CsvSource({"203.0.113.7, 203.0.113.7, 203.0.113.7", "::ffff:203.0.113.7, 203.0.113.7, 203.0.113.7",
			"2001:DB8::1, 2001:db8:0:0:0:0:0:1, 20010db800000000/64", "::1, 0:0:0:0:0:0:0:1, 0000000000000000/64"})
	void addresses(String raw, String text, String limitedPart) {
		ClientAddress address = ClientAddress.parse(raw);
		assertThat(address.text()).isEqualTo(text);
		assertThat(address.limitedPart()).isEqualTo(limitedPart);
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {"localhost", "1.2.3", "1.2.3.256", "01.2.3.4", "1.2.3.4:80", "[::1]", "fe80::1%eth0", "::g",
			"1:2:3", " 1.2.3.4", "face.example:1"})
	void noAddresses(String raw) {
		assertThat(ClientAddress.parse(raw)).isNull();
	}

	@Test
	void neverShown() {
		assertThat(ClientAddress.parse("203.0.113.7")).hasToString("ClientAddress[redacted]");
	}
}
