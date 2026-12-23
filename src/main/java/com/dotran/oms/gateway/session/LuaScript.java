package com.dotran.oms.gateway.session;

import org.springframework.data.redis.core.script.DigestUtils;
import org.springframework.data.redis.core.script.RedisScript;

/** A script whose hash is known from the start. Spring Data's own works it out behind a lock that every call takes. */
public record LuaScript<T>(String getScriptAsString, Class<T> getResultType, String getSha1) implements RedisScript<T> {

	public static <T> LuaScript<T> of(String text, Class<T> result) {
		return new LuaScript<>(text, result, DigestUtils.sha1DigestAsHex(text));
	}
}
