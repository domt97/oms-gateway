# oms-gateway — the only edge of the OMS

Part of the OMS. System-wide map, rules and other services: **`oms-workspace`**
(https://github.com/domt97/oms-workspace — `CLAUDE.md`, `architecture/`). The design of this component is ADR 0009 (staff
sign-in through an OMS form), its technology ADR 0009 *Gateway technology*; its rules are BR-USR-10 (per-address limits)
and BR-USR-12 (audit); its rollout is step 7d of `architecture/plans/store-staff-auth.md` ("oms-gateway, step 7d": the
design, refinements R1–R25 and the tests). How much review a change gets: workspace `CLAUDE.md` → *Review policy*.
Branches and CI: workspace `architecture/delivery.md`.

## Owns

The browser's only entry point: the proxied routes `/v1/store/**`, `/v1/inventory/**` and `/v1/order/**`, and the
`/auth/**` handlers that call auth-service. It owns the staff session (Redis, `OMS_SESSION`), CSRF, the access and
refresh tokens (Redis, AES-GCM), the token relay with refresh, the per-address limits and their audit. **No domain model
and no business data** (an edge component: ADR 0009; workspace `new-service` skill, *edge component*): no `domain` or `application` layer, no database, no oms-core. Port
**8078**; actuator on the management port **9078**.

**Status: skeleton.** The project starts and serves nothing yet: `SecurityConfig` denies every request (401, no login
page, no HTTP Basic) except `/actuator/health` on 9078. The 7d PRs add, in order: PR 1 `feature/edge-routes` (routes,
header hygiene, path guard, request id, errors, timeouts, body limits, actuator, the logging rules and BlockHound), PR 2a `feature/session-relay` (session, CSRF, token store, sign-in, `/auth/me`, logout, relay
and lease, limits, audit), PR 2b `feature/account-actions` (sign-up, change password, sign out everywhere).

## Stack

Spring Cloud Gateway on **WebFlux** (Netty), Spring Boot 4.2, Spring Cloud 2026.0, **Java 21** (ADR 0009 *Gateway
technology*). Gateway properties live under `spring.cloud.gateway.server.webflux.*`. Only this repository uses this
line: the services and oms-core stay on their own until their upgrade (open question 75).

## Layout

```
com.dotran.oms.gateway
├── OmsGatewayApplication
└── security               SecurityConfig (deny all but health; no login page, HTTP Basic or saved requests)
```

Packages are added by the 7d PRs by concern (for example `edge`, `error`, `session`, `relay`, `limit`, `auth`,
`audit`); keep this tree up to date with each one.

## Invariants (security boundary: passwords, tokens and session cookies pass through here)

1. **Reactive only: no blocking call on a Netty thread** (Redis, HTTP, files, `Thread.sleep`, synchronous log
   appenders). BlockHound fails the tests on one (from PR 1); any `allowBlockingCallsInside` entry is named and
   justified here.
2. **Nothing secret in a log line**, `toString`, exception message or metric: passwords, tokens, cookies, the CSRF
   token, client secrets, `Authorization` values, query strings. No Reactor Netty wiretap or access log.
3. **Never trust forwarded headers** (`server.forward-headers-strategy: none`; Spring Cloud Gateway's own
   `Forwarded` / `X-Forwarded-*` off: it adds them only with trusted proxies configured, which this gateway never sets,
   and the properties are off as a second guard; `OmsGatewayApplicationTests`): the client address comes only from the gateway's resolver with the known proxy
   hops, and the client's forwarding headers are stripped only from the outbound request, after it is resolved.
4. **`/internal/**`, `/actuator/**` and `/v1/*/admin/**` are never routed**; actuator only on 9078 (health; Redis
   left out), its `gateway` endpoint off (`management.endpoint.gateway.access: none`); routes fixed in configuration,
   none defined at run time.
5. **Never Spring Security's defaults**: every path is opened explicitly in `SecurityConfig`, whose chain covers both
   ports (9078 too: anything but health → 401); `EdgeDefaultsIT` checks that no login page, `WWW-Authenticate` or
   redirect is ever answered. `OmsGatewayApplicationTests` checks the switched-off beans are absent, not only the
   property values.

## Git workflow

`master` and `develop`; `develop` is the default branch. Branch from `develop` (`feature/…`, `fix/…`, `chore/…`), PR
into `develop`. Never push to `master` or `develop`.

## Build & run

- JDK 21 must be installed locally (a Gradle toolchain, no auto-download; CI uses Temurin 21). The wrapper pins
  Gradle 9.9.4 with its checksum. `./gradlew test`: config tests (no Docker). `./gradlew integrationTest`: the real
  server on 8078 and 9078 (`EdgeDefaultsIT`; later Redis and stub services through Testcontainers); not part of `test`
  or `check`, and the two ports must be free.
- Run: `./gradlew bootRun` (ports 8078 and 9078; `SERVER_PORT` and `MANAGEMENT_PORT` override them).
