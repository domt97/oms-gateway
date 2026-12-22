# oms-gateway

The only edge of the OMS (ADR 0009): will proxy `/v1/store/**`, `/v1/inventory/**` and `/v1/order/**` to the
services and own the staff session, CSRF, the token
relay and the per-address limits. Spring Cloud Gateway on WebFlux, Spring Boot 4.2, Java 21. No database, no oms-core.

```bash
./gradlew test               # unit and config tests
./gradlew integrationTest    # the real server on 8078 and 9078 (later Redis and stub services, Docker)
./gradlew bootRun            # port 8078, actuator on 9078
```

Details for contributors: `CLAUDE.md`; system map: `domt97/oms-workspace`.
