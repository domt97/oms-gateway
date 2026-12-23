package com.dotran.oms.gateway.support;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import reactor.blockhound.BlockHound;
import reactor.blockhound.BlockingOperationError;
import reactor.blockhound.integration.BlockHoundIntegration;

/** Remembers every blocking call BlockHound refuses, so one that is swallowed somewhere still fails the test. */
public class BlockingCalls implements BlockHoundIntegration {

	private static final List<Throwable> SEEN = new CopyOnWriteArrayList<>();
	private static final Set<String> CALLERS = ConcurrentHashMap.newKeySet();

	@Override
	public void applyTo(BlockHound.Builder builder) {
		// The only exceptions (CLAUDE.md, invariant 1): locks held for a few instructions, where two Netty threads that
		// meet wait for microseconds. BlockHound throwing inside them would leave the lock taken for good.
		String lettuceLock = "io.lettuce.core.protocol.SharedLock";
		builder.allowBlockingCallsInside(lettuceLock, "incrementWriters")
				.allowBlockingCallsInside(lettuceLock, "doExclusive")
				.allowBlockingCallsInside("org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory",
						"doInLock");
		builder.blockingMethodCallback(method -> {
			BlockingOperationError error = new BlockingOperationError(method);
			// Before it is thrown: BlockHound shortens the stack then.
			CALLERS.add(error.getMessage() + Arrays.stream(error.getStackTrace()).map(StackTraceElement::toString)
					.filter(frame -> !frame.contains("blockhound") && !frame.contains("BlockingCalls")).limit(20)
					.collect(Collectors.joining("\n\t", "\n\t", "\n")));
			SEEN.add(error);
			throw error;
		});
	}

	/** What was seen since the last call. */
	public static List<Throwable> drain() {
		List<Throwable> seen = List.copyOf(SEEN);
		SEEN.clear();
		CALLERS.clear();
		return seen;
	}

	/** The same, readable in a failed assertion: the call and who made it, one text per place. */
	static Set<String> describe() {
		Set<String> callers = Set.copyOf(CALLERS);
		drain();
		return callers;
	}
}
