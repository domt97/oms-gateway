package com.dotran.oms.gateway.auth;

import java.time.Duration;

import org.springframework.http.HttpStatus;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;
import com.dotran.oms.gateway.limit.AddressLimiter;
import com.dotran.oms.gateway.limit.ClientAddress;
import com.dotran.oms.gateway.session.Detached;
import com.dotran.oms.gateway.session.SessionCookie;
import com.dotran.oms.gateway.session.SessionRelay;
import com.dotran.oms.gateway.session.StaffSessions;

import reactor.core.publisher.Mono;

/** The browser's sign-in and session (ADR 0009). SecurityConfig has checked CSRF, Origin and, for {@code me}, the session. */
@RestController
@RequestMapping("/auth")
class AuthController {

	private final AuthReplies replies;
	private final AddressLimiter limiter;
	private final TwoTexts bodies;
	private final SignInFlow signIn;
	private final SessionCookie cookie;
	private final StaffSessions sessions;
	private final SessionEnder ender;
	private final JsonAnswer answers;
	private final ErrorResponseWriter errors;

	AuthController(AuthReplies replies, AddressLimiter limiter, TwoTexts bodies, SignInFlow signIn,
			SessionCookie cookie, StaffSessions sessions, SessionEnder ender, JsonAnswer answers, ErrorResponseWriter errors) {
		this.replies = replies;
		this.limiter = limiter;
		this.bodies = bodies;
		this.signIn = signIn;
		this.cookie = cookie;
		this.sessions = sessions;
		this.ender = ender;
		this.answers = answers;
		this.errors = errors;
	}

	/** 204; sets the cookie {@code XSRF-TOKEN} when the browser has none. */
	@GetMapping("/csrf")
	Mono<Void> csrf(ServerWebExchange exchange) {
		Mono<CsrfToken> token = exchange.getAttributeOrDefault(CsrfToken.class.getName(), Mono.empty());
		return token.then(answers.noContent(exchange));
	}

	@GetMapping("/me")
	Mono<Void> me(ServerWebExchange exchange) {
		SessionRelay.Access access = SessionRelay.of(exchange);
		return answers.ok(exchange,
				new JsonAnswer.User(access.session().userId(), access.session().displayName()));
	}

	@PostMapping("/login")
	Mono<Void> login(ServerWebExchange exchange) {
		return replies.limited(exchange, limiter::signIn,
				address -> replies.json(exchange, counted(exchange, address)));
	}

	private Mono<Void> counted(ServerWebExchange exchange, ClientAddress address) {
		return bodies.read(exchange, "username", "password", Credentials::new)
				.flatMap(sent -> signIn.signIn(sent, address, cookie.read(exchange)))
				.flatMap(outcome -> switch (outcome) {
					case SignInFlow.SignedIn in -> signedIn(exchange, in);
					case SignInFlow.Refused no -> errors.write(exchange, HttpStatus.UNAUTHORIZED,
							ErrorCode.INVALID_CREDENTIALS, "Invalid username or password");
					case SignInFlow.Relayed as -> relayed(exchange, as);
				})
				.onErrorResume(TwoTexts.MalformedException.class, malformed -> invalid(exchange));
	}

	private Mono<Void> signedIn(ServerWebExchange exchange, SignInFlow.SignedIn in) {
		return replies.newCsrfToken(exchange).then(Mono.defer(() -> {
			cookie.write(exchange, in.session().id());
			return answers.ok(exchange, new JsonAnswer.User(in.session().userId(), in.session().displayName()));
		}));
	}

	private Mono<Void> relayed(ServerWebExchange exchange, SignInFlow.Relayed as) {
		return switch (as.status()) {
			case 429 -> replies.tooMany(exchange, as.retryAfter());
			case 503 -> AuthReplies.unavailable(as.retryAfter());
			default -> invalid(exchange); // the gateway has checked the type and size itself
		};
	}

	/** 204 whatever the session's state, also without one and while Redis is down: the cookie goes. */
	@PostMapping("/logout")
	Mono<Void> logout(ServerWebExchange exchange) {
		String id = cookie.read(exchange);
		Mono<Void> end = id == null ? Mono.empty() : Detached.run(sessions.find(id)
				.flatMap(session -> sessions.delete(session).then(Mono.<Void>fromRunnable(() -> ender.endSet(session.tokenSetId()))))
				.timeout(Duration.ofSeconds(1)))
				.onErrorResume(Exception.class, failed -> {
					ender.notDeleted(failed);
					return Mono.empty();
				});
		return end.then(replies.newCsrfToken(exchange)).then(Mono.defer(() -> {
			cookie.expire(exchange);
			return answers.noContent(exchange);
		}));
	}

	private Mono<Void> invalid(ServerWebExchange exchange) {
		return errors.write(exchange, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION, "Invalid username or password format");
	}
}
