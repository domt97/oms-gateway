package com.dotran.oms.gateway.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.limit.ClientAddress;

/**
 * Failed account actions with the client's address (BR-USR-12): the logger {@code oms.gateway.audit}, the only one that
 * may show an address. Only what the gateway itself refuses; auth-service writes its own.
 */
@Component
public class AuditLog {

	private static final Logger audit = LoggerFactory.getLogger("oms.gateway.audit");

	public void addressLimit(String event, ClientAddress address) {
		audit.info("event={} reason=ADDRESS_LIMIT clientIp={}", event, address.text());
	}
}
