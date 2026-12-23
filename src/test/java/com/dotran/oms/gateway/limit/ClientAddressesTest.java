package com.dotran.oms.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class ClientAddressesTest {

	@Test
	void theEntryTheOutermostTrustedProxyWrote() {
		assertThat(ClientAddresses.forwarded(List.of("6.6.6.6, 1.1.1.1"), 1)).isEqualTo("1.1.1.1");
		assertThat(ClientAddresses.forwarded(List.of("6.6.6.6, 1.1.1.1 ,10.0.0.1"), 2)).isEqualTo("1.1.1.1");
		assertThat(ClientAddresses.forwarded(List.of("6.6.6.6", "1.1.1.1"), 1)).isEqualTo("1.1.1.1");
		assertThat(ClientAddresses.forwarded(List.of("6.6.6.6,1.1.1.1", "10.0.0.1"), 2)).isEqualTo("1.1.1.1");
	}

	@Test
	void unknownWhenAProxyIsMissingOrWroteNothing() {
		assertThat(ClientAddresses.forwarded(List.of(), 1)).isNull();
		assertThat(ClientAddresses.forwarded(List.of("1.1.1.1"), 2)).isNull();
		assertThat(ClientAddress.parse(ClientAddresses.forwarded(List.of("1.1.1.1,"), 1))).isNull();
	}
}
