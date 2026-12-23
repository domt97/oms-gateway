package com.dotran.oms.gateway.auth;

/** {@code {username, password}} as the browser sent it. auth-service checks the values. */
record Credentials(String username, String password) {

	@Override
	public String toString() {
		return "Credentials[redacted]";
	}
}
