package com.dotran.oms.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.DisconnectedClientHelper;

import io.netty.handler.timeout.ReadTimeoutException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

class EdgeErrorHandlerTest {

	@Test
	void aServiceThatIsDownIs503() {
		assertStatus(new ConnectException("refused"), HttpStatus.SERVICE_UNAVAILABLE);
		assertStatus(new UnknownHostException("stores"), HttpStatus.SERVICE_UNAVAILABLE);
		assertStatus(new IllegalStateException(new IOException("closed")), HttpStatus.SERVICE_UNAVAILABLE);
	}

	@Test
	void aServiceThatIsTooSlowIs504() {
		assertStatus(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "slow", new TimeoutException()),
				HttpStatus.GATEWAY_TIMEOUT);
		assertStatus(ReadTimeoutException.INSTANCE, HttpStatus.GATEWAY_TIMEOUT);
	}

	@Test
	void noFreeConnectionIs503AlthoughReportedAsATimeout() {
		var noConnection = new PoolAcquireTimeoutException(Duration.ofSeconds(1));
		assertThat(noConnection).isInstanceOf(TimeoutException.class);
		assertStatus(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "slow", noConnection),
				HttpStatus.SERVICE_UNAVAILABLE);
	}

	@Test
	void anythingElseIs500() {
		assertStatus(new IllegalArgumentException("bug"), HttpStatus.INTERNAL_SERVER_ERROR);
	}

	@Test
	void aCutOffAnswerNeverLooksLikeTheBrowsersOwnDisconnect() {
		MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/store/x"));
		exchange.getResponse().setComplete().block();
		IOException reset = new IOException("Connection reset by peer");
		assertThat(DisconnectedClientHelper.isClientDisconnectedException(reset)).isTrue();

		Throwable passedOn = catchThrowable(() -> new EdgeErrorHandler(null).handle(exchange, reset).block());

		assertThat(passedOn).isInstanceOf(ResponseCutOffException.class);
		assertThat(DisconnectedClientHelper.isClientDisconnectedException(passedOn)).isFalse();
	}

	private static void assertStatus(Throwable error, HttpStatus expected) {
		assertThat(EdgeErrorHandler.classify(error)).as("%s", error).isEqualTo(expected);
	}
}
