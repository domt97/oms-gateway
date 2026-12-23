package com.dotran.oms.gateway.session;

import reactor.core.publisher.Mono;

/** Work that must finish once begun, also when the browser closes the connection and its request is cancelled. */
public final class Detached {

	private Detached() {
	}

	/** Starts the work with the caller's context (request id); cancelling the result does not cancel the work. */
	public static <T> Mono<T> run(Mono<T> work) {
		return Mono.deferContextual(context -> {
			Mono<T> shared = work.contextWrite(own -> own.putAll(context)).cache();
			shared.subscribe(done -> { }, failed -> { });
			return shared;
		});
	}
}
