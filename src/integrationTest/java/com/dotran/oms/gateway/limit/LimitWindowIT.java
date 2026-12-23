package com.dotran.oms.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.dotran.oms.gateway.support.SessionIT;
import com.dotran.oms.gateway.support.StubService;

/** The clock window's end, with windows of two seconds. */
class LimitWindowIT extends SessionIT {

	@Autowired
	private AddressLimiter limiter;

	private Long count() {
		return limiter.count("test", Duration.ofSeconds(2), 2, ClientAddress.parse("203.0.113.7"), "TEST").block();
	}

	@Test
	void theCountStartsAgainInTheNextWindow() {
		int passed = 0;
		Long wait;
		while ((wait = count()) == null) {
			passed++;
		}
		assertThat(passed).as("2, or up to 4 across a boundary").isBetween(2, 4);
		assertThat(wait).isBetween(1L, 2L);
		StubService.pause(wait * 1000 + 20);
		assertThat(count()).isNull();
	}
}
