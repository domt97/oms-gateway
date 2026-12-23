package com.dotran.oms.gateway.auth;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.session.TokenStore;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Ends sessions at the identity provider that the gateway no longer holds, without making the browser wait: 8 at a
 * time, 500 waiting. One that fails or finds no room ends there by its own idle timeout.
 */
@Component
public class SessionEnder implements DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(SessionEnder.class);
	private static final Duration LIMIT = Duration.ofSeconds(8);

	private final AuthClient auth;
	private final TokenStore tokens;
	private final MeterRegistry metrics;
	private final ThreadPoolExecutor executor;

	public SessionEnder(AuthClient auth, @Lazy TokenStore tokens, MeterRegistry metrics) {
		this.auth = auth;
		this.tokens = tokens;
		this.metrics = metrics;
		this.executor = new ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(500),
				Thread.ofPlatform().name("session-end-", 0).factory());
		this.executor.allowCoreThreadTimeOut(true);
	}

	/** Ends the session this refresh token belongs to. */
	public void end(String refreshToken) {
		submit(() -> signOut(refreshToken));
	}

	/** Deletes the token set and ends the session it belongs to. */
	public void endSet(String tokenSetId) {
		submit(() -> {
			String refreshToken = tokens.take(tokenSetId).block(LIMIT);
			if (refreshToken != null) {
				signOut(refreshToken);
			}
		});
	}

	/** The same, also when Redis fails: then with the refresh token the caller read before. */
	void endSet(String tokenSetId, String knownRefreshToken) {
		submit(() -> {
			String refreshToken;
			try {
				refreshToken = tokens.take(tokenSetId).block(LIMIT);
			}
			catch (RuntimeException redisFailed) {
				refreshToken = knownRefreshToken;
			}
			if (refreshToken != null) { // else someone else has taken the set, and ends it
				signOut(refreshToken);
			}
		});
	}

	/** The session lives on in Redis until its idle timeout, or until its tokens are refused. */
	void notDeleted(Exception cause) {
		metrics.counter("gateway.session.end.failed").increment();
		log.warn("A session was not deleted: cause={}", cause.getClass().getName());
	}

	private void signOut(String refreshToken) {
		AuthAnswer answer = auth.signOut(refreshToken).block(LIMIT);
		if (answer == null || answer.status() != 204) {
			failed("status " + (answer == null ? "none" : answer.status()));
		}
	}

	private void submit(Runnable work) {
		Map<String, String> context = MDC.getCopyOfContextMap();
		try {
			executor.execute(() -> {
				if (context != null) {
					MDC.setContextMap(context);
				}
				try {
					work.run();
				}
				catch (RuntimeException e) {
					failed(e.getClass().getName());
				}
				finally {
					MDC.clear();
				}
			});
		}
		catch (RejectedExecutionException full) {
			failed("no room");
		}
	}

	private void failed(String cause) {
		metrics.counter("gateway.session.end.failed").increment();
		log.warn("A session was not ended at the identity provider: cause={}", cause);
	}

	@Override
	public void destroy() throws InterruptedException {
		executor.shutdown();
		executor.awaitTermination(5, TimeUnit.SECONDS);
	}
}
