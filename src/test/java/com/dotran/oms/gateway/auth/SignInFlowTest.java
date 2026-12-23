package com.dotran.oms.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dotran.oms.gateway.config.GatewayProperties;
import com.dotran.oms.gateway.session.StaffSessions;
import com.dotran.oms.gateway.session.TokenStore;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/** After a right password, a failure of any kind is the one refusal, at the same time, and ends the new session. */
class SignInFlowTest {

	private final AuthClient auth = mock(AuthClient.class);
	private final StaffSessions sessions = mock(StaffSessions.class);
	private final TokenStore tokens = mock(TokenStore.class);
	private final SessionEnder ender = mock(SessionEnder.class);

	@Test
	void anUnexpectedFailureWhileStoringIsARefusal() {
		when(tokens.create(any())).thenReturn(Mono.just("set"));
		when(sessions.signedIn(any(), any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("ended")));
		assertRefusedAtTheFloor();

		when(tokens.create(any())).thenThrow(new IllegalArgumentException("not even a Mono"));
		assertRefusedAtTheFloor();
	}

	private void assertRefusedAtTheFloor() {
		org.mockito.Mockito.clearInvocations(ender);
		when(auth.signIn(any(), any(), any())).thenReturn(Mono.just(new AuthAnswer(200, null, null,
				JsonMapper.builder().build().readTree("""
						{"userId":"11111111-2222-3333-4444-555555555555","displayName":"lan","accessToken":"a",
						"accessExpiresIn":300,"refreshToken":"r","refreshExpiresIn":2100}"""))));
		SignInFlow flow = new SignInFlow(auth, sessions, tokens, ender, new SimpleMeterRegistry(),
				new GatewayProperties(List.of("https://a.b"), true, 0, "dGVzdC1vbmx5LXRva2VuLWtleS0wMTIzNDU2Nzg5MCE=",
						"0123456789012345678901234567890123", null,
						new GatewayProperties.SignIn(60, Duration.ofMillis(300), Duration.ofMillis(100)), null, null,
						new GatewayProperties.ServiceToken(URI.create("http://x"), "oms-gateway", "s")));
		long start = System.nanoTime();
		assertThat(flow.signIn(new Credentials("lan", "s3cret"), null, null).block())
				.isInstanceOf(SignInFlow.Refused.class);
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(290));
		verify(ender).end("r");
	}
}
