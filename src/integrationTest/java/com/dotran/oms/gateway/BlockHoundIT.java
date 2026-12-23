package com.dotran.oms.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.dotran.oms.gateway.support.BlockingCalls;

import reactor.blockhound.BlockingOperationError;
import reactor.core.publisher.Mono;

/** BlockHound is installed: without this, a missing JVM flag would make the other tests pass for nothing. */
class BlockHoundIT {

	@Test
	void aBlockingCallOnANonBlockingThreadFailsAndIsRemembered() {
		BlockingCalls.drain();
		assertThatThrownBy(() -> Mono.delay(Duration.ofMillis(1)).doOnNext(tick -> {
			try {
				Thread.sleep(5);
			}
			catch (InterruptedException e) {
				throw new IllegalStateException(e);
			}
		}).block(Duration.ofSeconds(5))).hasRootCauseInstanceOf(BlockingOperationError.class);
		assertThat(BlockingCalls.drain()).hasSize(1);
	}
}
