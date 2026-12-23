package com.dotran.oms.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import tools.jackson.databind.json.JsonMapper;

/** The JSON of oms-core's {@code ErrorResponse} (rest/ErrorResponse.java), written with the application's own mapper. */
@SpringBootTest
class ErrorResponseContractTest {

	private static final Instant AT = Instant.parse("2026-12-22T10:00:00Z");

	@Autowired
	JsonMapper json;

	@Test
	void sameFieldsAsOmsCore() {
		assertThat(json.writeValueAsString(new ErrorResponse(AT, 404, "Not found", null, "/v1/x", "NOT_FOUND")))
				.isEqualTo("{\"timestamp\":\"2026-12-22T10:00:00Z\",\"status\":404,\"error\":\"Not found\","
						+ "\"errors\":null,\"path\":\"/v1/x\",\"code\":\"NOT_FOUND\"}");
	}

	@Test
	void codeIsLeftOutWhenNull() {
		assertThat(json.writeValueAsString(new ErrorResponse(AT, 400, "Bad", List.of("a"), "/v1/x", null)))
				.contains("\"errors\":[\"a\"]").doesNotContain("code");
	}
}
