package com.dotran.oms.gateway.auth;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import com.dotran.oms.gateway.error.AuthUnavailableException;
import com.dotran.oms.gateway.error.ErrorCode;
import com.dotran.oms.gateway.error.ErrorResponseWriter;
import com.dotran.oms.gateway.limit.AddressLimiter;
import com.dotran.oms.gateway.limit.ClientAddress;
import com.dotran.oms.gateway.limit.ClientAddresses;
import com.dotran.oms.gateway.session.Detached;
import com.dotran.oms.gateway.session.SessionCookie;
import com.dotran.oms.gateway.session.SessionRelay;
import com.dotran.oms.gateway.session.StaffSessions;

import reactor.core.publisher.Mono;

/** The browser's sign-in and session (ADR 0009). SecurityConfig has checked CSRF, Origin and, for {@code me}, the session. */
@RestController
@RequestMapping("/auth")
class AuthController {

	private static final Logger log = LoggerFactory.getLogger(AuthController.class);

	private final ClientAddresses addresses;
	private final AddressLimiter limiter;
	private final Credentials.Reader credentials;
	private final SignInFlow signIn;
	private final SessionCookie cookie;
	private final StaffSessions sessions;
	private final SessionEnder ender;
	private final ServerCsrfTokenRepository csrf;
	private final JsonAnswer answers;
	private final ErrorResponseWriter errors;

	AuthController(ClientAddresses addresses, AddressLimiter limiter, Credentials.Reader credentials, SignInFlow signIn,
			SessionCookie cookie, StaffSessions sessions, SessionEnder ender, ServerCsrfTokenRepository csrf,
			JsonAnswer answers, ErrorResponseWriter errors) {
		this.addresses = addresses;
		this.limiter = limiter;
		this.credentials = credentials;
		this.signIn = signIn;
		this.cookie = cookie;
		this.sessions = sessions;
		this.ender = ender;
		this.csrf = csrf;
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
		ClientAddress address = addresses.of(exchange);
		if (address == null) {
			log.error("The client's address is unknown: check oms.gateway.trusted-proxy-hops");
			return Mono.error(new AuthUnavailableException());
		}
		// Counted before anything about the request is looked at (BR-USR-10).
		return limiter.signIn(address).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
				.flatMap(wait -> wait.isPresent() ? tooMany(exchange, wait.get()) : counted(exchange, address));
	}

	private Mono<Void> counted(ServerWebExchange exchange, ClientAddress address) {
		if (!Credentials.Reader.isJson(exchange)) {
			return errors.write(exchange, HttpStatus.UNSUPPORTED_MEDIA_TYPE, ErrorCode.UNSUPPORTED_MEDIA_TYPE,
					"Content-Type must be application/json");
		}
		return credentials.read(exchange)
				.flatMap(sent -> signIn.signIn(sent, address, cookie.read(exchange)))
				.flatMap(outcome -> switch (outcome) {
					case SignInFlow.SignedIn in -> signedIn(exchange, in);
					case SignInFlow.Refused no -> errors.write(exchange, HttpStatus.UNAUTHORIZED,
							ErrorCode.INVALID_CREDENTIALS, "Invalid username or password");
					case SignInFlow.Relayed as -> relayed(exchange, as);
				})
				.onErrorResume(Credentials.MalformedException.class, malformed -> invalid(exchange));
	}

	private Mono<Void> signedIn(ServerWebExchange exchange, SignInFlow.SignedIn in) {
		return newCsrfToken(exchange).then(Mono.defer(() -> {
			cookie.write(exchange, in.session().id());
			return answers.ok(exchange, new JsonAnswer.User(in.session().userId(), in.session().displayName()));
		}));
	}

	private Mono<Void> relayed(ServerWebExchange exchange, SignInFlow.Relayed as) {
		return switch (as.status()) {
			case 429 -> tooMany(exchange, as.retryAfter() == null ? 60 : as.retryAfter());
			case 503 -> Mono.error(as.retryAfter() == null ? new AuthUnavailableException()
					: new AuthUnavailableException(as.retryAfter()));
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
		return end.then(newCsrfToken(exchange)).then(Mono.defer(() -> {
			cookie.expire(exchange);
			return answers.noContent(exchange);
		}));
	}

	private Mono<Void> newCsrfToken(ServerWebExchange exchange) {
		return csrf.generateToken(exchange).flatMap(token -> csrf.saveToken(exchange, token));
	}

	private Mono<Void> tooMany(ServerWebExchange exchange, long retryAfter) {
		return errors.write(exchange, HttpStatus.TOO_MANY_REQUESTS, ErrorCode.RATE_LIMITED,
				"Too many attempts, try again later", retryAfter);
	}

	private Mono<Void> invalid(ServerWebExchange exchange) {
		return errors.write(exchange, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION, "Invalid username or password format");
	}
}
