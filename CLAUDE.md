# oms-gateway — the only edge of the OMS

Part of the OMS. System-wide map, rules and other services: **`oms-workspace`** (https://github.com/domt97/oms-workspace
— `CLAUDE.md`, `architecture/`). The design of this component is ADR 0009 (staff sign-in through an OMS form) and ADR
0010 (customers use the same account and session), the cart's route ADR 0011, its technology ADR 0009 *Gateway
technology*; its rules are BR-USR-10 (per-address limits) and BR-USR-12 (audit); its flows are `store-staff-access.md`,
`customer-accounts.md` and `cart.md` in `architecture/flows/`. Refinements R1–R25 are in the last version of the deleted
rollout plan, linked from ADR 0008 *Rollout*. How much review a change gets: workspace `CLAUDE.md` → *Review policy*. Branches and CI: workspace
`architecture/delivery.md`.

## Owns

The browser's only entry point: the proxied routes `/v1/store/**`, `/v1/inventory/**`, `/v1/order/**`,
`/v1/customer/**` and `/v1/cart/**`, and the `/auth/**` handlers that call auth-service. It owns the session (Redis,
`OMS_SESSION`; one for staff and customers, the classes still say *staff*), CSRF, the access and refresh tokens (Redis,
AES-GCM), the token relay with refresh, the per-address limits and their audit. **No domain model and no business data** (an edge component:
ADR 0009; workspace `new-service` skill, *edge component*): no `domain` or `application` layer, no database, no
oms-core. Port **8078**; actuator on the management port **9078**.

**Status:** step 7d is built. Its browser client is oms-web. The tests run the relay against stubs; against the real
stores-, inventory-, order-, customer- and cart-service it is checked by hand. Repeat that check when the relay or
a service's token check changes: a read and a write on each service, a non-member (404), a token refresh, a password change, sign
out everywhere.

## Stack

Spring Cloud Gateway on **WebFlux** (Netty), Spring Boot 4.2, Spring Cloud 2026.0, **Java 21** (ADR 0009 *Gateway
technology*). Gateway properties live under `spring.cloud.gateway.server.webflux.*`. Only this repository uses this
line: the services and oms-core stay on their own until their upgrade (open question 75).

## Layout

```
com.dotran.oms.gateway
├── OmsGatewayApplication
├── config     GatewayProperties (oms.gateway.*: a missing or weak setting stops the startup)
├── edge       RequestContextFilter (request id, error answers, the request line), PathGuardFilter + PathGuard (400/404),
│              BodyLimitFilter (1 MB on /v1, 4 KB on /auth → 413), OutboundRequestHeaders (also adds the session's token) /
│              DownstreamResponseHeaders (what crosses the edge), ProxyClientConfig, ManagementPort (arrived on 9078?)
├── security   SecurityConfig (what is open, what needs a session), CsrfSettings (CSRF header = cookie, Origin allow-list)
├── session    GatewayRedis (every Redis call: down or slow → 503), StaffSessions (the session), SessionCookie,
│              TokenStore + TokenCipher (the encrypted token sets, leases), SessionRelay (session → access token, refresh),
│              Detached (work a closed browser connection must not cancel), LuaScript
├── auth       AuthController (/auth/csrf, login, me, logout), SignInFlow, AccountController (/auth/sign-up, password,
│              sign-out-everywhere), PasswordChangeFlow, AuthReplies and TwoTexts (shared), AuthClient (calls to auth-service),
│              ServiceTokenHolder (the gateway's own token; readiness), SessionEnder (sign-outs after the answer)
├── limit      ClientAddresses + ClientAddress (who is calling), AddressLimiter (BR-USR-10)
├── audit      AuditLog (BR-USR-12)
├── error      ErrorResponse (copy of oms-core's), ErrorCode, ErrorResponseWriter, EdgeErrorHandler (failure → 503/504/413/500),
│              AuthUnavailableException, PayloadTooLargeException, ClientGone (the browser left),
│              ResponseCutOffException (broken off after the headers)
└── logging    RequestIdAccessor, UserId (Reactor context → MDC)
```

Order of a request: `RequestContextFilter` → `PathGuardFilter` → `BodyLimitFilter` → Spring Security (Origin → CSRF →
session and token through `SessionRelay`) → `UserId` filter (it needs the session) → route (`application.yaml`) or
`AuthController` → header filters → the service. Spring runs the filters and the security chain on the management port too: a new `WebFilter` meant
for the edge asks `ManagementPort` first; the chain itself refuses every edge path there.

Sign-in: the address limit (before anything of the body is read) → the body → an existing session looked up →
auth-service, asked once → the token set and the session stored within 100 ms → cookie. Keep this tree up to date.

Change password: the session (refreshed when needed) → the body → the lease `pwchange:{userId}`, else 409 → the session
read again → auth-service, asked once → the session follows the answer → the lease released → the answer.

## Redis

One primary, **not a cluster** (the scripts use keys of different slots). Every key starts with `oms:gw:`:

| Key | Holds | Ends |
|---|---|---|
| `session:sessions:{id}` | the user's id, name and `tokenSetId`; text and numbers only | 30 min idle (pushed back at most once a minute) |
| `tokens:{setId}` | `gen` and `ct`, the tokens encrypted (AES-GCM, bound to `setId`) | with the refresh token |
| `refresh:{setId}` | who may refresh this set now | 10 s |
| `pwchange:{userId}` | who is changing this user's password now | 20 s |
| `limit:signin:{minute}:{HMAC of the address}`, `limit:signup:{hour}:…` | a count | 5 s after the minute or hour |

A new `OMS_GATEWAY_TOKEN_KEY` signs everyone out; a new `OMS_GATEWAY_LIMITER_KEY` resets the limits.

## Invariants (security boundary: passwords, tokens and session cookies pass through here)

1. **Reactive only: no blocking call on a Netty thread** (Redis, HTTP, files, `Thread.sleep`, synchronous log
   appenders). BlockHound fails the tests on one; every exception is named here and in `support/BlockingCalls`. Today:
   Lettuce's `SharedLock` (`incrementWriters`, `doExclusive`) and Spring Data's `LettuceConnectionFactory.doInLock`, both
   held for a few instructions once connected. The first connection is opened inside `doInLock` too, which BlockHound then
   does not see: only the scheduler opens it, and `GatewayRedis.call` lets no request through before (`connected`). `UUID.randomUUID()` and `SecureRandom` count (`/dev/urandom`): on `boundedElastic`. Scripts are `LuaScript`s:
   Spring Data's own hashes behind a lock.
2. **Nothing secret in a log line**, `toString`, exception message or metric: passwords, tokens, cookies, the CSRF
   token, client secrets, `Authorization` values, query strings. No Reactor Netty wiretap or access log. The client's
   address belongs in the audit log only: `reactor.netty.http.server`, `reactor.netty.channel` and
   `reactor.netty.transport` are off because their warnings and errors carry it. The log
   pins in `application.yaml` are never lowered (`LoggingConfigTest`, `SecretLoggingIT` with the root at TRACE).
   `EdgeErrorHandler` logs exception types, never messages. The address appears only in `oms.gateway.audit`, which has an
   appender of its own.
3. **Never trust forwarded headers** (`server.forward-headers-strategy: none`; Spring Cloud Gateway's own
   `Forwarded` / `X-Forwarded-*` off: it adds them only with trusted proxies configured, which this gateway never sets,
   and the properties are off as a second guard; `OmsGatewayApplicationTests`): the client address comes only from `ClientAddresses` with the known proxy
   hops (fewer entries than hops, or no address → 503, never the proxy's own), and the client's forwarding headers are stripped only from the outbound request, after it is resolved.
4. **`/internal/**`, `/actuator/**` and `/v1/*/admin/**` are never routed**; actuator only on 9078 (health and metrics; Redis
   left out), its `gateway` endpoint off (`management.endpoint.gateway.access: none`); routes fixed in configuration,
   none defined at run time.
5. **Never Spring Security's defaults**: every path is opened explicitly in `SecurityConfig`, whose chain covers both
   ports (9078 too: anything but health and metrics → 401); `EdgeDefaultsIT` checks that no login page, `WWW-Authenticate` or
   redirect is ever answered. `OmsGatewayApplicationTests` checks the switched-off beans are absent, not only the
   property values.
6. **An answer that breaks off is never made to look complete**: once the headers are sent, an error closes the
   connection (`ResponseCutOffException`).
7. **Timeouts:** connect 1 s; response headers 20 s (import 70 s) → 504; 75 s without a byte of an answer moving (the
   service is silent or the browser stopped reading) → cut off; it stays above every route timeout. Connections: `FIXED` pool, 500 per service, 1 s to get one, else 503
   (the default `ELASTIC` ignores the acquire timeout). A request is never sent twice once its headers are out. Calls to
   auth-service: its budget + 2 s each, at most once, connections and a breaker of their own for sign-ins, for sign-ups, for the account actions and for refresh
   and sign-out.
8. **After auth-service was asked, a sign-in has two answers about the password:** a session, or the one 401
   `INVALID_CREDENTIALS` at 1.15 s. A lost answer, a session that could not be stored and a slow Redis are that 401 too: a
   503 would tell that the password was right. 503 only when nothing was sent, or auth-service itself said so.
9. **At most one refresh per token set, across instances** (lease): a refresh token works once, and using it again
   makes the identity provider refuse every later refresh of that session. A refresh and a sign-in run to their end when the browser goes away (`Detached`).
10. **A late request never undoes a newer one:** token sets change only at the generation that was read, a session is
    deleted only while it still names the set that ended, and a 401 never clears the cookie (only a sign-out does).
11. **401 means signed out, 503 means unknown.** Redis or auth-service down never answers 401; a sign-out always answers 204.
12. **Every request that may change something passes Origin and CSRF first**, sign-in included. The CSRF token is read from
    the header only, never from a form body.

13. **After auth-service was asked to change a password, only its "not changed" answers keep the session** (the list in
    `PasswordChangeFlow.decide`, by status and code; the same list as its `AuthControllerSliceTest.changePasswordAllowList`:
    change both together). Anything else ends the session: a session that outlives a password that may be new is worse
    than a needless sign-in. It is ended in Redis (retried) and, also when Redis fails, at the identity provider with the
    refresh token read before the call. The user is always the session's own, never an id from the browser.
14. **A password change does not undo a sign-out or a new sign-in** that came before its new session is stored: the session
    moves on only if it still holds the token set the change began with (`StaffSessions.passwordChanged`). Accepted, as at
    a sign-in: a sign-out between that step and the arrival of the new cookie finds no session, and the cookie then stands.

## What to alert on (no backend yet: workspace open question 70)

`http.server.requests` by `status`: 503 (a service down, or no free connection), 504 (too slow), 500 (a bug);
`reactor.netty.connection.provider.pending.connections` > 0 for a minute (a hung service is using up its 500
connections). `gateway.tokens.decrypt_failed` > 0 (the token key changed or Redis was written to);
`gateway.auth_client.refused` > 0 (auth-service refuses the gateway's own token: nobody can sign in); a rise of
`gateway.refresh.refused` (refresh tokens used twice, or stolen), `gateway.sign_in.store_failed`,
`gateway.password_change.store_failed`, `gateway.password_change{outcome=unknown}`,
`gateway.session.end.failed` (also a sign-out that could not delete the session), `gateway.redis.unavailable` or `gateway.limit.refused`; the breakers `auth-sign-in`, `auth-sign-up`,
`auth-account` and `auth-session` open (`resilience4j.circuitbreaker.state`); readiness down after a start (no service token). The request line says `client-closed` when the browser went away: not a failure.

## Git workflow

`master` and `develop`; `develop` is the default branch. Branch from `develop` (`feature/…`, `fix/…`, `chore/…`), PR
into `develop`. Never push to `master` or `develop`.

## Build & run

- JDK 21 must be installed locally (a Gradle toolchain, no auto-download; CI uses Temurin 21). The wrapper pins
  Gradle 9.9.4 with its checksum. `./gradlew test`: unit and config tests (no Docker). `./gradlew integrationTest`: the real
  server (Docker is needed: a Redis container), `EdgeDefaultsIT` on 8078 and 9078 (they must be free), the others (base class `support/EdgeIT`) on random ports
  in front of stub services; not part of `test` or `check`. Both together, faster:
  `./gradlew test integrationTest --parallel --configuration-cache`.
- Run: `SPRING_PROFILES_ACTIVE=localdev ./gradlew bootRun` (ports 8078 and 9078; `SERVER_PORT` and `MANAGEMENT_PORT` override them). Services: `STORES_SERVICE_URL`,
  `INVENTORY_SERVICE_URL`, `ORDER_SERVICE_URL`, `CUSTOMER_SERVICE_URL`, `CART_SERVICE_URL`, `AUTH_SERVICE_URL` (default: their local ports). It needs Redis
  (`REDIS_HOST`, `REDIS_PORT`), Keycloak and auth-service from the workspace's `development` setup.
- In Docker: `Dockerfile` copies the jar that `./gradlew bootJar` built; `development`'s `docker/apps.sh up` builds and starts it with the other services
  (its `docs/local-apps.md`). A setting with a `localhost` default needs its container address in that repo's `docker-compose.apps.yml`.
- Settings without a default outside `localdev`: `GATEWAY_ALLOWED_ORIGINS`, `GATEWAY_TRUSTED_PROXY_HOPS`,
  `OMS_GATEWAY_TOKEN_KEY` (32 bytes, Base64), `OMS_GATEWAY_LIMITER_KEY` (32 bytes or more), `OMS_GATEWAY_CLIENT_SECRET`,
  `KEYCLOAK_BASE_URL`. A wrong number of proxy hops makes everyone share one limit, or lets anyone evade it.
