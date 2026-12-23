package com.dotran.oms.gateway.limit;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The network address a request came from. The same grammar as auth-service's {@code ClientIp}, never resolved: a
 * dotted IPv4, or an IPv6 literal without zone or brackets; IPv4 mapped into IPv6 becomes IPv4. Personal data: only the
 * audit log may show it.
 */
public final class ClientAddress {

	private static final int MAX_LENGTH = 45;
	private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])";
	private static final Pattern IPV4 = Pattern.compile(OCTET + "(\\." + OCTET + "){3}");
	/** Starts with a hex digit or ':': otherwise the JDK would take it for a name and resolve it. */
	private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:][0-9a-fA-F:.]*");

	private final String text;
	private final String limitedPart;

	private ClientAddress(String text, String limitedPart) {
		this.text = text;
		this.limitedPart = limitedPart;
	}

	/** Null when the value is no address. */
	static ClientAddress parse(String raw) {
		if (raw == null || raw.isEmpty() || raw.length() > MAX_LENGTH) {
			return null;
		}
		if (IPV4.matcher(raw).matches()) {
			return new ClientAddress(raw, raw);
		}
		if (raw.indexOf(':') < 0 || !IPV6.matcher(raw).matches()) {
			return null;
		}
		try {
			InetAddress parsed = InetAddress.getByName(raw);
			if (parsed instanceof Inet4Address) {
				return new ClientAddress(parsed.getHostAddress(), parsed.getHostAddress());
			}
			return new ClientAddress(parsed.getHostAddress(),
					HexFormat.of().formatHex(((Inet6Address) parsed).getAddress(), 0, 8) + "/64");
		}
		catch (UnknownHostException e) {
			return null;
		}
	}

	/** For auth-service and the audit log only. */
	public String text() {
		return text;
	}

	/** What a limit counts by: the IPv4 address, or the IPv6 /64 (one subscriber has a whole /64). */
	String limitedPart() {
		return limitedPart;
	}

	@Override
	public String toString() {
		return "ClientAddress[redacted]";
	}
}
