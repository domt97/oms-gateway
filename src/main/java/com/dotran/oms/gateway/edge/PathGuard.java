package com.dotran.oms.gateway.edge;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Decides from the raw path alone what the edge even looks at. Paths a service could read differently from the gateway
 * are refused (400); everything outside the public API is unknown here (404). No route, header or session is involved.
 */
final class PathGuard {

	enum Verdict {
		PASS, MALFORMED, UNKNOWN
	}

	/** The gateway's own handlers under {@code /auth}. */
	private static final Set<String> AUTH = Set.of("csrf", "sign-up", "login", "me", "password", "logout",
			"sign-out-everywhere");

	private static final Set<String> SERVICES = Set.of("store", "inventory", "order", "customer", "cart");

	private PathGuard() {
	}

	static Verdict check(String rawPath) {
		if (rawPath == null || !rawPath.startsWith("/")) {
			return Verdict.UNKNOWN;
		}
		String lower = rawPath.toLowerCase(Locale.ROOT);
		if (lower.contains("//") || lower.contains("\\") || lower.contains(";") || lower.contains("%2f")
				|| lower.contains("%5c") || lower.contains("%25") || lower.contains("%3b")) {
			return Verdict.MALFORMED;
		}
		List<String> segments = new ArrayList<>();
		for (String raw : rawPath.substring(1).split("/", -1)) {
			String segment = decode(raw);
			if (segment == null || segment.equals(".") || segment.equals("..")
					|| segment.chars().anyMatch(Character::isISOControl)) {
				return Verdict.MALFORMED;
			}
			segments.add(segment);
		}
		if (segments.size() == 2 && segments.get(0).equals("auth")) {
			return AUTH.contains(segments.get(1)) ? Verdict.PASS : Verdict.UNKNOWN;
		}
		// No trailing slash either: "/stores/" would match the pattern "/stores/*".
		boolean routed = segments.size() >= 3 && segments.get(0).equals("v1") && SERVICES.contains(segments.get(1))
				&& !segments.get(segments.size() - 1).isEmpty() && !segments.get(2).equalsIgnoreCase("admin");
		return routed ? Verdict.PASS : Verdict.UNKNOWN;
	}

	/** Percent-decoded as strict UTF-8; null when malformed (also an overlong form such as {@code %c0%af}). */
	private static String decode(String raw) {
		if (raw.indexOf('%') < 0) {
			return raw;
		}
		byte[] in = raw.getBytes(StandardCharsets.UTF_8);
		ByteBuffer out = ByteBuffer.allocate(in.length);
		for (int i = 0; i < in.length; i++) {
			if (in[i] != '%') {
				out.put(in[i]);
				continue;
			}
			int high = i + 2 < in.length ? Character.digit(in[i + 1], 16) : -1;
			int low = i + 2 < in.length ? Character.digit(in[i + 2], 16) : -1;
			if (high < 0 || low < 0) {
				return null;
			}
			out.put((byte) (high * 16 + low));
			i += 2;
		}
		try {
			return StandardCharsets.UTF_8.newDecoder().decode(out.flip()).toString();
		}
		catch (CharacterCodingException e) {
			return null;
		}
	}
}
