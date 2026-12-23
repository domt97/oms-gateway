package com.dotran.oms.gateway.session;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.HttpCookie;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.config.GatewayProperties;

/** The browser's side of a session: the cookie {@code OMS_SESSION}. */
@Component
public class SessionCookie {

	public static final String NAME = "OMS_SESSION";

	private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

	private final boolean secure;

	public SessionCookie(GatewayProperties properties) {
		this.secure = properties.secureCookies();
	}

	/** The session id sent, or null: none, more than one, or not one of ours. */
	public String read(ServerWebExchange exchange) {
		List<HttpCookie> sent = exchange.getRequest().getCookies().getOrDefault(NAME, List.of());
		return sent.size() == 1 && ID.matcher(sent.get(0).getValue()).matches() ? sent.get(0).getValue() : null;
	}

	public void write(ServerWebExchange exchange, String sessionId) {
		exchange.getResponse().addCookie(cookie(sessionId).build());
	}

	/**
	 * Only at sign-out. A 401 leaves the cookie alone: it may answer an old request while a sign-in in another tab has
	 * just set a new one.
	 */
	public void expire(ServerWebExchange exchange) {
		exchange.getResponse().addCookie(cookie("").maxAge(0).build());
	}

	private ResponseCookie.ResponseCookieBuilder cookie(String value) {
		return ResponseCookie.from(NAME, value).httpOnly(true).secure(secure).sameSite("Lax").path("/");
	}
}
