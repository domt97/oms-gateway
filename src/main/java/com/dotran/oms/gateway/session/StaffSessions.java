package com.dotran.oms.gateway.session;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.session.Session;
import org.springframework.session.data.redis.ReactiveRedisSessionRepository;
import org.springframework.stereotype.Component;

import com.dotran.oms.gateway.config.GatewayProperties;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The sessions in Redis (Spring Session's repository, without its web filter: the gateway decides itself when a session
 * is read, saved and answered as a cookie, so an anonymous request never touches it and no save runs after an answer is
 * decided).
 */
@Component
public class StaffSessions {

	static final String NAMESPACE = GatewayRedis.PREFIX + "session";

	/** Field of the session's hash that names the token set; scripts compare it. */
	static final String TOKEN_SET_FIELD = "sessionAttr:tokenSetId";

	private static final String USER_ID = "userId";
	private static final String DISPLAY_NAME = "displayName";
	private static final String TOKEN_SET_ID = "tokenSetId";

	/** The idle timeout is pushed back at most this often: one write a minute, not one a request. */
	private static final Duration TOUCH_EVERY = Duration.ofMinutes(1);

	/** Only when the session still exists: saving it otherwise would leave half a session after a sign-out. */
	private static final RedisScript<Long> TOUCH = LuaScript.of("""
			if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
			redis.call('HSET', KEYS[1], 'lastAccessedTime', ARGV[1])
			redis.call('PEXPIRE', KEYS[1], ARGV[2])
			return 1
			""", Long.class);

	/**
	 * Spring Session's own change of id goes on without the old session when that has just ended. The full time to live
	 * from here on: a session in its last moments must not end between this step and the next.
	 */
	private static final RedisScript<Long> MOVE = LuaScript.of("""
			if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
			redis.call('RENAME', KEYS[1], KEYS[2])
			redis.call('PEXPIRE', KEYS[2], ARGV[1])
			return 1
			""", Long.class);

	private static final RedisScript<Long> DELETE_IF_SET = LuaScript.of("""
			if redis.call('HGET', KEYS[1], '%s') == ARGV[1] then return redis.call('DEL', KEYS[1]) end
			return 0
			""".formatted(TOKEN_SET_FIELD), Long.class);

	/**
	 * KEYS: old and new session. A new id and token set in one step, only for a session that still holds the old set.
	 * Asking again after a lost answer is harmless.
	 */
	private static final RedisScript<Long> SWAP = LuaScript.of("""
			if redis.call('HGET', KEYS[2], '%1$s') == ARGV[2] then return 1 end
			if redis.call('HGET', KEYS[1], '%1$s') ~= ARGV[1] then return 0 end
			redis.call('RENAME', KEYS[1], KEYS[2])
			redis.call('HSET', KEYS[2], '%1$s', ARGV[2], 'lastAccessedTime', ARGV[3])
			redis.call('PEXPIRE', KEYS[2], ARGV[4])
			return 1
			""".formatted(TOKEN_SET_FIELD), Long.class);

	private final GatewayRedis redis;
	private final ReactiveStringRedisTemplate strings;
	private final Store<?> store;
	private final Duration idleTimeout;

	public StaffSessions(GatewayRedis redis, ReactiveRedisConnectionFactory connections,
			ReactiveStringRedisTemplate strings, GatewayProperties properties) {
		this.redis = redis;
		this.strings = strings;
		this.idleTimeout = properties.session().idleTimeout();
		RedisSerializer<String> text = RedisSerializer.string();
		ReactiveRedisSessionRepository repository = new ReactiveRedisSessionRepository(new ReactiveRedisTemplate<>(
				connections, RedisSerializationContext.<String, Object>newSerializationContext(text).value(new FieldSerializer())
						.hashKey(text).hashValue(new FieldSerializer()).build()));
		repository.setRedisKeyNamespace(NAMESPACE);
		repository.setDefaultMaxInactiveInterval(idleTimeout);
		this.store = store(repository);
	}

	/** Empty when there is none, it has expired, or it is not whole. */
	public Mono<StaffSession> find(String id) {
		return redis.call(store.read(id));
	}

	/**
	 * The session of a user who just signed in, always under a new id. An existing session of that browser is renamed and
	 * overwritten; when it ended meanwhile (a second sign-in or a sign-out), a new one is made.
	 */
	public Mono<StaffSession> signedIn(String existingId, String userId, String displayName, String tokenSetId) {
		return redis.call(store.signedIn(existingId, userId, displayName, tokenSetId));
	}

	/**
	 * The same user's session after a password change: a new id and the new tokens. Empty when the session ended or was
	 * signed in again before this step: a password change does not bring back what a sign-out ended.
	 */
	public Mono<StaffSession> passwordChanged(StaffSession session, String tokenSetId) {
		return Mono.fromCallable(() -> UUID.randomUUID().toString()).subscribeOn(Schedulers.boundedElastic())
				.flatMap(newId -> Mono.defer(() -> redis.call(strings.execute(SWAP, List.of(key(session.id()), key(newId)),
						List.of(FieldSerializer.encode(session.tokenSetId()), FieldSerializer.encode(tokenSetId),
								FieldSerializer.encode(System.currentTimeMillis()), Long.toString(idleTimeout.toMillis())))
						.next())).retryWhen(GatewayRedis.SHORT_FAILURE).filter(swapped -> swapped == 1)
						.map(swapped -> new StaffSession(newId, session.userId(), session.displayName(), tokenSetId)));
	}

	Mono<Void> touch(String id) {
		return redis.call(strings.execute(TOUCH, List.of(key(id)),
				List.of(FieldSerializer.encode(System.currentTimeMillis()), Long.toString(idleTimeout.toMillis()))).then());
	}

	/** Deletes the session, unless it has moved on to another token set. */
	public Mono<Void> delete(StaffSession session) {
		return redis.call(strings.execute(DELETE_IF_SET, List.of(key(session.id())),
				List.of(FieldSerializer.encode(session.tokenSetId()))).then());
	}

	static String key(String id) {
		return NAMESPACE + ":sessions:" + id;
	}

	private <S extends Session> Store<S> store(org.springframework.session.ReactiveSessionRepository<S> repository) {
		return new Store<>(repository);
	}

	private final class Store<S extends Session> {

		private final org.springframework.session.ReactiveSessionRepository<S> repository;

		Store(org.springframework.session.ReactiveSessionRepository<S> repository) {
			this.repository = repository;
		}

		Mono<StaffSession> read(String id) {
			return load(id).flatMap(session -> {
				String userId = session.getAttribute(USER_ID);
				String displayName = session.getAttribute(DISPLAY_NAME);
				String tokenSetId = session.getAttribute(TOKEN_SET_ID);
				if (userId == null || displayName == null || tokenSetId == null) {
					return Mono.empty();
				}
				StaffSession found = new StaffSession(id, userId, displayName, tokenSetId);
				boolean recent = session.getLastAccessedTime().isAfter(Instant.now().minus(TOUCH_EVERY));
				return recent ? Mono.just(found) : touch(id).thenReturn(found);
			});
		}

		Mono<StaffSession> signedIn(String existingId, String userId, String displayName, String tokenSetId) {
			Mono<S> fresh = Mono.defer(repository::createSession);
			if (existingId == null) {
				return fresh.flatMap(session -> save(session, userId, displayName, tokenSetId));
			}
			// The new id comes from the system's random source: not on a Netty thread.
			return Mono.fromCallable(() -> UUID.randomUUID().toString()).subscribeOn(Schedulers.boundedElastic())
					.flatMap(newId -> strings
							.execute(MOVE, List.of(key(existingId), key(newId)), List.of(Long.toString(idleTimeout.toMillis()))).next()
							.filter(moved -> moved == 1).flatMap(moved -> load(newId)))
					.flatMap(session -> save(session, userId, displayName, tokenSetId))
					.switchIfEmpty(fresh.flatMap(session -> save(session, userId, displayName, tokenSetId)));
		}

		private Mono<S> load(String id) {
			// IllegalStateException: a session cut in half (one of its writes was lost). It is no session.
			return repository.findById(id).onErrorResume(IllegalStateException.class, broken -> Mono.empty());
		}

		private Mono<StaffSession> save(S session, String userId, String displayName, String tokenSetId) {
			session.setAttribute(USER_ID, userId);
			session.setAttribute(DISPLAY_NAME, displayName);
			session.setAttribute(TOKEN_SET_ID, tokenSetId);
			session.setLastAccessedTime(Instant.now());
			return repository.save(session)
					.then(Mono.fromSupplier(() -> new StaffSession(session.getId(), userId, displayName, tokenSetId)));
		}
	}

	/** Text and whole numbers only: nothing read from Redis can create any other object. */
	static final class FieldSerializer implements RedisSerializer<Object> {

		static String encode(Object value) {
			return switch (value) {
				case String text -> "s" + text;
				case Long number -> "l" + number;
				case Integer number -> "i" + number;
				default -> throw new SerializationException("Unsupported type " + value.getClass().getName());
			};
		}

		@Override
		public byte[] serialize(Object value) {
			return value == null ? new byte[0] : encode(value).getBytes(StandardCharsets.UTF_8);
		}

		@Override
		public Object deserialize(byte[] bytes) {
			if (bytes == null || bytes.length == 0) {
				return null;
			}
			String text = new String(bytes, StandardCharsets.UTF_8);
			String value = text.substring(1);
			return switch (text.charAt(0)) {
				case 's' -> value;
				case 'l' -> Long.valueOf(value);
				case 'i' -> Integer.valueOf(value);
				default -> throw new SerializationException("Unknown field type");
			};
		}
	}
}
