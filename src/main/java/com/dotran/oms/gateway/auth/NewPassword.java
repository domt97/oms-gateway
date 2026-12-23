package com.dotran.oms.gateway.auth;

/** {@code {currentPassword, newPassword}} as the browser sent it. auth-service checks the values. */
record NewPassword(String currentPassword, String newPassword) {

	@Override
	public String toString() {
		return "NewPassword[redacted]";
	}
}
