package com.dotran.oms.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;

import io.netty.handler.timeout.ReadTimeoutException;

/** Only when nothing was sent may a sign-in answer 503: otherwise the password may have been checked. */
class AuthClientTest {

	@Test
	void notSentOnlyWhenNoConnectionWasMade() {
		assertThat(AuthClient.notSent(new ConnectException())).isTrue();
		assertThat(AuthClient.notSent(new RuntimeException(new IOException(new UnknownHostException())))).isTrue();

		assertThat(AuthClient.notSent(new TimeoutException())).isFalse();
		assertThat(AuthClient.notSent(new IOException("Connection reset by peer"))).isFalse();
		assertThat(AuthClient.notSent(new RuntimeException(ReadTimeoutException.INSTANCE))).isFalse();
	}

	@Test
	void aCauseThatLoopsEnds() {
		Exception first = new Exception();
		first.initCause(new Exception(first));
		assertThat(AuthClient.notSent(first)).isFalse();
	}
}
