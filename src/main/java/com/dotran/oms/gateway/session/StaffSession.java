package com.dotran.oms.gateway.session;

/** A signed-in user's session: no token, only the id of the set that holds them. */
public record StaffSession(String id, String userId, String displayName, String tokenSetId) {

	@Override
	public String toString() {
		return "StaffSession[userId=" + userId + "]";
	}
}
