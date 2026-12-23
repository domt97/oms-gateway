package com.dotran.oms.gateway.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import reactor.blockhound.BlockHound;
import reactor.blockhound.BlockingOperationError;
import reactor.blockhound.integration.BlockHoundIntegration;

/** Remembers every blocking call BlockHound refuses, so one that is swallowed somewhere still fails the test. */
public class BlockingCalls implements BlockHoundIntegration {

	private static final List<Throwable> SEEN = new CopyOnWriteArrayList<>();

	@Override
	public void applyTo(BlockHound.Builder builder) {
		builder.blockingMethodCallback(method -> {
			BlockingOperationError error = new BlockingOperationError(method);
			SEEN.add(error);
			throw error;
		});
	}

	/** What was seen since the last call. */
	public static List<Throwable> drain() {
		List<Throwable> seen = List.copyOf(SEEN);
		SEEN.clear();
		return seen;
	}
}
