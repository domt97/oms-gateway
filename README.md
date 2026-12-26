# oms-gateway

The only edge of the OMS (ADR 0009): proxies `/v1/store/**`, `/v1/inventory/**`, `/v1/order/**`, `/v1/customer/**` and
`/v1/cart/**` to the services and owns the session of staff and customers (sign-in, sign-out, sign-up and the password
under `/auth`), CSRF, the token relay and the per-address limits. Spring Cloud Gateway on WebFlux, Spring Boot 4.2, Java 21. No
database, no oms-core.

```bash
./gradlew test               # unit and config tests
./gradlew integrationTest    # the real server in front of stub services and a Redis container (Docker; 8078 and 9078 must be free)
SPRING_PROFILES_ACTIVE=localdev ./gradlew bootRun    # port 8078, actuator on 9078; needs Redis, Keycloak, auth-service
(cd ../development/docker && ./apps.sh up oms-gateway)   # as a container (development repo, docs/local-apps.md)
```

Details for contributors: `CLAUDE.md`; system map: `domt97/oms-workspace`.
