package com.dotran.oms.gateway.edge;

import java.net.InetSocketAddress;

import org.springframework.core.env.Environment;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

/**
 * Tells whether a request arrived on the management port. Spring runs the application's web filters and security chain
 * on that port too. Only the socket's own port decides, never a header; when anything is unknown the answer is no, so
 * the edge rules apply.
 */
@Component
public class ManagementPort {

	private final Environment env;

	public ManagementPort(Environment env) {
		this.env = env;
	}

	public boolean received(ServerHttpRequest request) {
		InetSocketAddress local = request.getLocalAddress();
		// Read per request: the ports are known only once each server has started.
		Integer management = env.getProperty("local.management.port", Integer.class);
		Integer application = env.getProperty("local.server.port", Integer.class);
		return local != null && management != null && !management.equals(application)
				&& local.getPort() == management;
	}
}
