package com.dotran.oms.gateway.logging;

import org.slf4j.MDC;

import com.dotran.oms.gateway.edge.RequestId;

import io.micrometer.context.ThreadLocalAccessor;

/**
 * Copies the request id between Reactor's context and the MDC ({@code spring.reactor.context-propagation: auto}), so
 * library log lines have it too, whatever thread they run on. Registered in {@code META-INF/services}.
 */
public class RequestIdAccessor implements ThreadLocalAccessor<String> {

	@Override
	public Object key() {
		return RequestId.KEY;
	}

	@Override
	public String getValue() {
		return MDC.get(RequestId.KEY);
	}

	@Override
	public void setValue(String value) {
		MDC.put(RequestId.KEY, value);
	}

	@Override
	public void setValue() {
		MDC.remove(RequestId.KEY);
	}
}
