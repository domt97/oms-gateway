package com.dotran.oms.gateway.session;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The token sets in Redis, {@code oms:gw:tokens:{setId}} = {@code {gen, ct}}: {@code ct} the encrypted tokens,
 * {@code gen} counts the refreshes. A set is changed or deleted only when it still has the generation the caller read, so
 * a late caller never overwrites or ends what another one stored. The scripts take keys of different sets of data:
 * Redis runs as one primary, not as a cluster.
 */
@Component
public class TokenStore {

	/** What a refused refresh did. */
	enum Refused {
		/** The set and its session are gone. */
		ENDED,
		/** Someone stored a newer set: nothing deleted. */
		MOVED_ON,
		/** The user's password is being changed: nothing deleted. */
		PASSWORD_CHANGING
	}

	/** @param generation 1 at sign-in, one more after each refresh */
	public record Stored(String setId, long generation, Tokens tokens) {
	}

	record LeaseState(boolean held, long generation) {
	}

	private static final Logger log = LoggerFactory.getLogger(TokenStore.class);

	/** Above the longest refresh call (6 s) and the store step after it. */
	static final Duration LEASE = Duration.ofSeconds(10);

	/** Above all of a password change: reads before it (0.6 s), its timeout (14 s), storing (2 s), ending (1.7 s). */
	public static final Duration PASSWORD_CHANGE = Duration.ofSeconds(20);

	private static final RedisScript<Long> CREATE = LuaScript.of("""
			redis.call('HSET', KEYS[1], 'gen', 1, 'ct', ARGV[1])
			redis.call('PEXPIRE', KEYS[1], ARGV[2])
			return 1
			""", Long.class);

	private static final RedisScript<Long> REPLACE = LuaScript.of("""
			if redis.call('HGET', KEYS[1], 'gen') ~= ARGV[1] then return 0 end
			redis.call('HSET', KEYS[1], 'gen', ARGV[2], 'ct', ARGV[3])
			redis.call('PEXPIRE', KEYS[1], ARGV[4])
			return 1
			""", Long.class);

	/** KEYS: set, session, password-change lease. */
	private static final RedisScript<Long> END_REFUSED = LuaScript.of("""
			if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
			if redis.call('HGET', KEYS[1], 'gen') ~= ARGV[1] then return 0 end
			redis.call('DEL', KEYS[1])
			if redis.call('HGET', KEYS[2], '%s') == ARGV[2] then redis.call('DEL', KEYS[2]) end
			return 1
			""".formatted(StaffSessions.TOKEN_SET_FIELD), Long.class);

	private static final RedisScript<String> TAKE = LuaScript.of("""
			local ct = redis.call('HGET', KEYS[1], 'ct')
			redis.call('DEL', KEYS[1])
			return ct
			""", String.class);

	private static final RedisScript<Long> RELEASE = LuaScript.of("""
			if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
			return 0
			""", Long.class);

	/** KEYS: lease, set. The generation, negative when no lease is held; 0 when there is no set. */
	private static final RedisScript<Long> LEASE_STATE = LuaScript.of("""
			local gen = tonumber(redis.call('HGET', KEYS[2], 'gen') or '0')
			if redis.call('EXISTS', KEYS[1]) == 1 then return gen end
			return -gen
			""", Long.class);

	private final GatewayRedis redis;
	private final ReactiveStringRedisTemplate strings;
	private final TokenCipher cipher;
	private final MeterRegistry metrics;

	TokenStore(GatewayRedis redis, ReactiveStringRedisTemplate strings, TokenCipher cipher, MeterRegistry metrics) {
		this.redis = redis;
		this.strings = strings;
		this.cipher = cipher;
		this.metrics = metrics;
	}

	/** Stores a new set and answers its id. */
	public Mono<String> create(Tokens tokens) {
		return Mono.fromCallable(() -> {
			String setId = UUID.randomUUID().toString();
			return new String[] {setId, cipher.seal(setId, tokens)};
		}).subscribeOn(Schedulers.boundedElastic()).flatMap(sealed -> redis
				.call(strings.execute(CREATE, List.of(key(sealed[0])), List.of(sealed[1], timeToLive(tokens))).then())
				.thenReturn(sealed[0]));
	}

	/** Empty when there is no such set. A set that does not open ends with {@link TokenCipher.UnreadableException}. */
	Mono<Stored> read(String setId) {
		return redis.call(strings.<String, String>opsForHash().multiGet(key(setId), List.of("gen", "ct")))
				.filter(fields -> fields.size() == 2 && fields.get(0) != null && fields.get(1) != null)
				.map(fields -> new Stored(setId, Long.parseLong(fields.get(0)), open(setId, fields.get(1))));
	}

	/** False when the set is gone or has another generation. */
	Mono<Boolean> replace(Stored old, Tokens tokens) {
		return Mono.fromCallable(() -> cipher.seal(old.setId(), tokens)).subscribeOn(Schedulers.boundedElastic())
				.flatMap(sealed -> redis.call(strings.execute(REPLACE, List.of(key(old.setId())),
						List.of(Long.toString(old.generation()), Long.toString(old.generation() + 1), sealed,
								timeToLive(tokens))).next()))
				.map(replaced -> replaced == 1);
	}

	Mono<Refused> endRefused(StaffSession session, Stored refused) {
		return redis.call(strings.execute(END_REFUSED,
				List.of(key(refused.setId()), StaffSessions.key(session.id()), passwordChangeKey(session.userId())),
				List.of(Long.toString(refused.generation()), StaffSessions.FieldSerializer.encode(refused.setId())))
				.next()).map(result -> result == 1 ? Refused.ENDED
						: result == 0 ? Refused.MOVED_ON : Refused.PASSWORD_CHANGING);
	}

	/** The set's refresh token; empty when there is no such set or it does not open. */
	public Mono<String> refreshToken(String setId) {
		return read(setId).map(stored -> stored.tokens().refreshToken())
				.onErrorResume(TokenCipher.UnreadableException.class, unreadable -> Mono.empty());
	}

	/** Deletes the set and answers its refresh token, so the caller can end the session at the identity provider. */
	public Mono<String> take(String setId) {
		return redis.call(strings.execute(TAKE, List.of(key(setId)), List.of()).next())
				.map(stored -> open(setId, stored).refreshToken())
				.onErrorResume(TokenCipher.UnreadableException.class, unreadable -> Mono.empty());
	}

	Mono<Void> delete(String setId) {
		return redis.call(strings.delete(key(setId))).then();
	}

	/** The right to refresh this set, across all instances; false while another one has it. */
	Mono<Boolean> lease(String setId, String owner) {
		return redis.call(strings.opsForValue().setIfAbsent(leaseKey(setId), owner, LEASE));
	}

	Mono<Void> release(String setId, String owner) {
		return redis.call(strings.execute(RELEASE, List.of(leaseKey(setId)), List.of(owner)).then());
	}

	/**
	 * The right to change this user's password; false while another request has it. While it is held, no refused refresh
	 * deletes a session ({@link #endRefused}): the change ends the old tokens before the new ones are stored.
	 */
	public Mono<Boolean> leasePasswordChange(String userId, String owner) {
		return redis.call(strings.opsForValue().setIfAbsent(passwordChangeKey(userId), owner, PASSWORD_CHANGE));
	}

	public Mono<Void> releasePasswordChange(String userId, String owner) {
		return redis.call(strings.execute(RELEASE, List.of(passwordChangeKey(userId)), List.of(owner)).then());
	}

	Mono<LeaseState> leaseState(String setId) {
		return redis.call(strings.execute(LEASE_STATE, List.of(leaseKey(setId), key(setId)), List.of()).next())
				.map(gen -> new LeaseState(gen > 0, Math.abs(gen)));
	}

	private Tokens open(String setId, String stored) {
		try {
			return cipher.open(setId, stored);
		}
		catch (TokenCipher.UnreadableException e) {
			metrics.counter("gateway.tokens.decrypt_failed").increment();
			log.error("Stored tokens cannot be read (was the token key changed?): the session ends");
			throw e;
		}
	}

	private static String timeToLive(Tokens tokens) {
		return Long.toString(Math.max(1000, Duration.between(Instant.now(), tokens.refreshExpiresAt()).toMillis()));
	}

	static String key(String setId) {
		return GatewayRedis.PREFIX + "tokens:" + setId;
	}

	static String leaseKey(String setId) {
		return GatewayRedis.PREFIX + "refresh:" + setId;
	}

	/** Held while a password change runs. */
	static String passwordChangeKey(String userId) {
		return GatewayRedis.PREFIX + "pwchange:" + userId;
	}
}
