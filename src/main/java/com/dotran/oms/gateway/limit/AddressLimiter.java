package com.dotran.oms.gateway.limit;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.audit.AuditLog;
import com.dotran.oms.gateway.config.GatewayProperties;
import com.dotran.oms.gateway.session.GatewayRedis;
import com.dotran.oms.gateway.session.LuaScript;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * BR-USR-10: at most so many attempts from one address in a fixed clock window, whatever their outcome. Counted in Redis
 * by Redis's clock, so every instance shares one count and one window. Redis down → no attempt passes.
 */
@Component
public class AddressLimiter {

	private static final Logger log = LoggerFactory.getLogger(AddressLimiter.class);

	/** Answers the count in this window and the milliseconds left of it. */
	private static final RedisScript<List> COUNT = LuaScript.of("""
			local now = redis.call('TIME')
			local ms = now[1] * 1000 + math.floor(now[2] / 1000)
			local size = tonumber(ARGV[1])
			local window = math.floor(ms / size)
			local ends = (window + 1) * size
			local key = KEYS[1] .. string.format('%.0f', window) .. ':' .. ARGV[2]
			local count = redis.call('INCR', key)
			if redis.call('PTTL', key) < 0 then
				redis.call('PEXPIREAT', key, string.format('%.0f', ends + 5000))
			end
			return {count, ends - ms}
			""", List.class);

	private final GatewayRedis redis;
	private final ReactiveStringRedisTemplate strings;
	private final AuditLog audit;
	private final MeterRegistry metrics;
	private final SecretKeySpec key;
	private final int signInsPerMinute;
	private final int signUpsPerHour;

	public AddressLimiter(GatewayRedis redis, ReactiveStringRedisTemplate strings, AuditLog audit, MeterRegistry metrics,
			GatewayProperties properties) {
		this.redis = redis;
		this.strings = strings;
		this.audit = audit;
		this.metrics = metrics;
		this.key = new SecretKeySpec(properties.limiterKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
		this.signInsPerMinute = properties.signIn().perMinute();
		this.signUpsPerHour = properties.signUp().perHour();
		hash("warm-up"); // loads the JDK's crypto classes now, not on a Netty thread
	}

	/** Counts a sign-in. Empty when it may go on, else the seconds until the window ends. */
	public Mono<Long> signIn(ClientAddress address) {
		return count("signin", Duration.ofMinutes(1), signInsPerMinute, address, "SIGN_IN_FAILED");
	}

	/** Counts a sign-up. Empty when it may go on, else the seconds until the window ends. */
	public Mono<Long> signUp(ClientAddress address) {
		return count("signup", Duration.ofHours(1), signUpsPerHour, address, "SIGN_UP_REFUSED");
	}

	Mono<Long> count(String limit, Duration window, int max, ClientAddress address, String event) {
		return redis.call(strings.execute(COUNT, List.of(GatewayRedis.PREFIX + "limit:" + limit + ":"),
				List.of(Long.toString(window.toMillis()), hash(address.limitedPart()))).next()).flatMap(result -> {
					long count = ((Number) result.get(0)).longValue();
					long left = ((Number) result.get(1)).longValue();
					if (count <= max) {
						return Mono.empty();
					}
					metrics.counter("gateway.limit.refused", "limit", limit).increment();
					if (count == max + 1) {
						audit.addressLimit(event, address); // once per address and window
					}
					else {
						log.warn("Address limit reached: limit={}", limit);
					}
					return Mono.just(Math.max(1, (left + 999) / 1000));
				});
	}

	private String hash(String part) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(key);
			return Base64.getUrlEncoder().withoutPadding()
					.encodeToString(mac.doFinal(part.getBytes(StandardCharsets.UTF_8)));
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("HMAC-SHA256 is unavailable", e);
		}
	}
}
