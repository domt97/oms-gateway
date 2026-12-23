package com.dotran.oms.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.netty.channel.AbortedException;
import tools.jackson.databind.json.JsonMapper;

class ClientGoneTest {

	private final MockServerWebExchange exchange =
			MockServerWebExchange.from(MockServerHttpRequest.post("/v1/store/x"));

	@Test
	void aBrokenConnectionMeansTheBrowserLeft() {
		ClientGone.markIfDisconnected(exchange, new IOException("Connection reset"));
		assertThat(ClientGone.happenedOn(exchange)).isTrue();

		MockServerWebExchange other = MockServerWebExchange.from(MockServerHttpRequest.post("/v1/store/x"));
		ClientGone.markIfDisconnected(other, AbortedException.beforeSend());
		assertThat(ClientGone.happenedOn(other)).isTrue();
	}

	/** Such as the body read twice: an empty 200 here would report a write that was never sent. */
	@Test
	void anyOtherBodyErrorStaysA500() {
		IllegalStateException readTwice = new IllegalStateException("Rejecting additional inbound receiver");
		ClientGone.markIfDisconnected(exchange, readTwice);

		new EdgeErrorHandler(new ErrorResponseWriter(JsonMapper.builder().build())).handle(exchange, readTwice).block();

		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
		assertThat(exchange.getResponse().getBodyAsString().block()).contains("INTERNAL_ERROR");
	}
}
