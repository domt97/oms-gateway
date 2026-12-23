package com.dotran.oms.gateway.error;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * The gateway's copy of oms-core's {@code ErrorResponse}: the same JSON, so oms-web reads one shape whoever answers.
 * {@code errors} is written as null, {@code code} is left out when null (ErrorResponseContractTest).
 */
@JsonPropertyOrder({"timestamp", "status", "error", "errors", "path", "code"})
public record ErrorResponse(Instant timestamp, Integer status, String error, List<String> errors, String path,
		@JsonInclude(JsonInclude.Include.NON_NULL) String code) {
}
