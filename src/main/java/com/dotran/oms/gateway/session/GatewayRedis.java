package com.dotran.oms.gateway.session;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.error.AuthUnavailableException;

import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import io.lettuce.core.RedisException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/** Every Redis call of the gateway goes through {@link #call}: Redis down or slow is one answer, 503. */
@Component
public class GatewayRedis {

	/** Every key of the gateway starts with this. */
	public static final String PREFIX = "oms:gw:";

	/** For what must not be lost to a short failure, and is harmless to repeat: at most 1.7 s with the timeouts here. */
	public static final Retry SHORT_FAILURE = Retry.fixedDelay(3, Duration.ofMillis(300))
			.filter(AuthUnavailableException.class::isInstance).onRetryExhaustedThrow((spec, signal) -> signal.failure());

	private static final Logger log = LoggerFactory.getLogger(GatewayRedis.class);

	private final LettuceConnectionFactory connections;
	private final Counter unavailable;
	private volatile boolean connected;

	public GatewayRedis(LettuceConnectionFactory connections, MeterRegistry metrics) {
		this.connections = connections;
		this.unavailable = metrics.counter("gateway.redis.unavailable");
	}

	/**
	 * Opens the shared connection, on the scheduler's thread: Spring Data opens it on first use and waits for it, which
	 * must not happen on a Netty thread. Once open, Lettuce reconnects by itself.
	 */
	@Scheduled(fixedDelay = 1000)
	void connect() {
		if (connected) {
			return;
		}
		try {
			connections.getReactiveConnection();
			connected = true;
		}
		catch (DataAccessException | RedisException e) {
			log.warn("Redis unavailable: cause={}", e.getClass().getName());
		}
	}

	public <T> Mono<T> call(Mono<T> operation) {
		return Mono.defer(() -> connected ? operation : Mono.error(new TimeoutException("not connected")))
				.onErrorMap(GatewayRedis::isUnavailable, error -> {
					unavailable.increment();
					log.warn("Redis unavailable: cause={}", error.getClass().getName());
					return new AuthUnavailableException();
				});
	}

	/** Some of Lettuce's own exceptions come through Spring Data untranslated. */
	private static boolean isUnavailable(Throwable error) {
		return error instanceof DataAccessException || error instanceof RedisException || error instanceof TimeoutException;
	}

	@Configuration
	static class Options {

		/** While disconnected a command fails at once instead of waiting in a queue. */
		@Bean
		LettuceClientOptionsBuilderCustomizer rejectCommandsWhileDisconnected() {
			return options -> options.disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS);
		}
	}
}
