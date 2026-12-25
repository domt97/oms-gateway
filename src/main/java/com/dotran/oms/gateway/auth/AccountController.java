package com.dotran.oms.gateway.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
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
import com.dotran.oms.gateway.session.StaffSession;
import com.dotran.oms.gateway.session.StaffSessions;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * Sign-up, change password and sign out everywhere (BR-USR-08, BR-USR-11). SecurityConfig has checked CSRF, Origin and,
 * for the last two, the session: the user is always the session's own.
 */
@RestController
@RequestMapping("/auth")
class AccountController {

	private static final Logger log = LoggerFactory.getLogger(AccountController.class);
	private static final String POLICY = "The password does not meet the password rule";
	private static final String MALFORMED_SIGN_UP = "Invalid username or password format";
	/** BR-USR-08, and auth-service's own limit on the prefix. oms-web shows this text as it is. */
	private static final String HANDLE_RULE = "The username must have 3 to 64 characters: letters a-z, digits, dot, "
			+ "underscore or hyphen, with at least one letter. It must not start with service-account-";

	private final AuthReplies replies;
	private final AddressLimiter limiter;
	private final TwoTexts bodies;
	private final AuthClient auth;
	private final PasswordChangeFlow passwords;
	private final StaffSessions sessions;
	private final SessionCookie cookie;
	private final SessionEnder ender;
	private final JsonAnswer answers;
	private final ErrorResponseWriter errors;
	private final MeterRegistry metrics;

	AccountController(AuthReplies replies, AddressLimiter limiter, TwoTexts bodies, AuthClient auth,
			PasswordChangeFlow passwords, StaffSessions sessions, SessionCookie cookie, SessionEnder ender,
			JsonAnswer answers, ErrorResponseWriter errors, MeterRegistry metrics) {
		this.replies = replies;
		this.limiter = limiter;
		this.bodies = bodies;
		this.auth = auth;
		this.passwords = passwords;
		this.sessions = sessions;
		this.cookie = cookie;
		this.ender = ender;
		this.answers = answers;
		this.errors = errors;
		this.metrics = metrics;
	}

	/** 201, and no session: the user signs in next. */
	@PostMapping("/sign-up")
	Mono<Void> signUp(ServerWebExchange exchange) {
		return replies.limited(exchange, limiter::signUp, address -> replies.json(exchange,
				bodies.read(exchange, "username", "password", Credentials::new)
						.flatMap(sent -> auth.signUp(sent.username(), sent.password(), address)
								.flatMap(answer -> signedUp(exchange, answer, sent.password().isEmpty())))
						.onErrorResume(AuthCallException.class, failed -> {
							// Maybe created: trying again then answers HANDLE_TAKEN, and the user can sign in.
							count("gateway.sign_up", "unavailable");
							return AuthReplies.unavailable(null);
						})
						.onErrorResume(TwoTexts.MalformedException.class,
								malformed -> invalid(exchange, MALFORMED_SIGN_UP))));
	}

	private Mono<Void> signedUp(ServerWebExchange exchange, AuthAnswer answer, boolean noPassword) {
		String userId = answer.status() == 201 ? answer.text("userId") : null;
		if (userId != null && SignInFlow.USER_ID.matcher(userId).matches()) {
			count("gateway.sign_up", "created");
			return answers.created(exchange, new JsonAnswer.SignedUp(userId));
		}
		count("gateway.sign_up", answer.code() == null ? "unexpected" : answer.code().toLowerCase(java.util.Locale.ROOT));
		if (answer.is(400, "VALIDATION")) {
			// auth-service does not say which of the two; an empty password is the only one that is no policy refusal.
			return invalid(exchange, noPassword ? MALFORMED_SIGN_UP : HANDLE_RULE);
		}
		if (answer.is(409, "HANDLE_TAKEN")) {
			return errors.write(exchange, HttpStatus.CONFLICT, ErrorCode.HANDLE_TAKEN, "This username is taken");
		}
		if (answer.is(422, "PASSWORD_POLICY")) {
			return errors.write(exchange, HttpStatus.UNPROCESSABLE_CONTENT, ErrorCode.PASSWORD_POLICY, POLICY);
		}
		if (!answer.is(503, "AUTH_UNAVAILABLE")) {
			log.error("Unexpected answer to a sign-up: status={} code={}", answer.status(), answer.code());
		}
		return AuthReplies.unavailable(answer.retryAfter());
	}

	@PostMapping("/password")
	Mono<Void> changePassword(ServerWebExchange exchange) {
		StaffSession session = SessionRelay.of(exchange).session();
		return replies.withAddress(exchange, address -> replies.json(exchange,
				bodies.read(exchange, "currentPassword", "newPassword", NewPassword::new)
						.flatMap(sent -> change(exchange, session, sent, address))
						.onErrorResume(TwoTexts.MalformedException.class,
								malformed -> invalid(exchange, "Invalid password format"))));
	}

	private Mono<Void> change(ServerWebExchange exchange, StaffSession session, NewPassword sent, ClientAddress address) {
		return passwords.change(session, sent, address).flatMap(outcome -> switch (outcome) {
			case PasswordChangeFlow.Changed changed -> {
				// Without a session the cookie stays: it may be newer than this request (only a sign-out clears it).
				if (changed.session() != null) {
					cookie.write(exchange, changed.session().id());
				}
				yield answers.ok(exchange, new JsonAnswer.PasswordChanged(changed.session() != null,
						changed.otherSessionsSignedOut()));
			}
			case PasswordChangeFlow.NotChanged no -> notChanged(exchange, no);
			case PasswordChangeFlow.SessionOver over -> errors.write(exchange, HttpStatus.UNAUTHORIZED,
					ErrorCode.UNAUTHENTICATED, "Authentication required");
			case PasswordChangeFlow.InProgress other -> errors.write(exchange, HttpStatus.CONFLICT,
					ErrorCode.PASSWORD_CHANGE_IN_PROGRESS, "The password is being changed by another request");
			case PasswordChangeFlow.Unknown maybe -> errors.write(exchange, HttpStatus.SERVICE_UNAVAILABLE,
					ErrorCode.PASSWORD_CHANGE_UNKNOWN, "The password may have been changed: sign in again",
					maybe.retryAfter() == null ? 5 : maybe.retryAfter());
		});
	}

	private Mono<Void> notChanged(ServerWebExchange exchange, PasswordChangeFlow.NotChanged no) {
		return switch (no.code()) {
			case RATE_LIMITED -> replies.tooMany(exchange, no.retryAfter());
			case CURRENT_PASSWORD_INVALID -> errors.write(exchange, HttpStatus.UNPROCESSABLE_CONTENT, no.code(),
					"The current password is not right");
			case PASSWORD_POLICY -> errors.write(exchange, HttpStatus.UNPROCESSABLE_CONTENT, no.code(), POLICY);
			case VALIDATION -> invalid(exchange, "Invalid password format");
			default -> AuthReplies.unavailable(no.retryAfter());
		};
	}

	/** 204 when every session of the user is over, this one too; otherwise 503 and this one stays. */
	@PostMapping("/sign-out-everywhere")
	Mono<Void> signOutEverywhere(ServerWebExchange exchange) {
		StaffSession session = SessionRelay.of(exchange).session();
		// Not cancelled with the request: this session must not outlive the others.
		return Detached.run(auth.signOutEverywhere(session.userId()).flatMap(answer -> {
			if (answer.status() != 204) {
				if (!answer.is(503, "AUTH_UNAVAILABLE")) {
					log.error("Unexpected answer to a sign-out everywhere: status={} code={}", answer.status(), answer.code());
				}
				return AuthReplies.unavailable(answer.retryAfter()).thenReturn(false);
			}
			return sessions.delete(session).onErrorResume(Exception.class, failed -> {
				ender.notDeleted(failed); // its tokens are over: it ends at the next refresh
				return Mono.empty();
			}).then(Mono.fromSupplier(() -> {
				ender.endSet(session.tokenSetId());
				return true;
			}));
		}).onErrorResume(AuthCallException.class, failed -> AuthReplies.unavailable(null).thenReturn(false))
				.doOnNext(done -> count("gateway.sign_out_everywhere", "signed_out"))
				.doOnError(failed -> count("gateway.sign_out_everywhere", "unavailable")))
				.then(replies.newCsrfToken(exchange)).then(Mono.defer(() -> {
					cookie.expire(exchange);
					return answers.noContent(exchange);
				}));
	}

	private Mono<Void> invalid(ServerWebExchange exchange, String message) {
		return errors.write(exchange, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION, message);
	}

	private void count(String name, String outcome) {
		metrics.counter(name, "outcome", outcome).increment();
	}
}
