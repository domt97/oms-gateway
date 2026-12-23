package com.dotran.oms.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;

class RequestIdTest {

	@Test
	void aWellFormedIdIsKept() {
		assertThat(RequestId.resolve(headers("aZ09._-"))).isEqualTo("aZ09._-");
		assertThat(RequestId.resolve(headers("a".repeat(64)))).hasSize(64);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", " ", "a b", "a\nb", "é", "a/b"})
	void anythingElseIsReplaced(String sent) {
		assertThat(UUID.fromString(RequestId.resolve(headers(sent)))).isNotNull();
	}

	@Test
	void missingTooLongOrRepeatedIsReplaced() {
		assertThat(UUID.fromString(RequestId.resolve(new HttpHeaders()))).isNotNull();
		assertThat(UUID.fromString(RequestId.resolve(headers("a".repeat(65))))).isNotNull();
		assertThat(UUID.fromString(RequestId.resolve(headers("a", "b")))).isNotNull();
	}

	private static HttpHeaders headers(String... ids) {
		HttpHeaders headers = new HttpHeaders();
		for (String id : ids) {
			headers.add(RequestId.HEADER, id);
		}
		return headers;
	}
}
