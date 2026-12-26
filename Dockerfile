# The image of oms-gateway: a jar that is already built, on a Java 21 runtime.
#   ./gradlew bootJar && docker build -t oms/oms-gateway:local .
# The jar is built outside.
# No profile is active by default. The addresses of Redis and the services default to localhost: they are used silently when not set. The others stop the start.
# A real environment must set (and pin a fuller tag than 21-jre):
#   REDIS_HOST, REDIS_PORT, AUTH_SERVICE_URL and STORES_, INVENTORY_, ORDER_, CUSTOMER_ and CART_SERVICE_URL
#   SPRING_DATA_REDIS_USERNAME, _PASSWORD, _SSL_ENABLED where Redis has a user
#   KEYCLOAK_BASE_URL, OMS_GATEWAY_CLIENT_SECRET, OMS_GATEWAY_TOKEN_KEY, OMS_GATEWAY_LIMITER_KEY
#   GATEWAY_ALLOWED_ORIGINS, GATEWAY_TRUSTED_PROXY_HOPS

FROM eclipse-temurin:21-jre AS layers
WORKDIR /work
# Fails when more than one jar is there (an old version): run ./gradlew clean bootJar.
COPY build/libs/*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination layers

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --no-create-home app
WORKDIR /app
# From the layer that changes least to the one that changes with every build.
COPY --from=layers /work/layers/dependencies/ ./
COPY --from=layers /work/layers/spring-boot-loader/ ./
COPY --from=layers /work/layers/snapshot-dependencies/ ./
COPY --from=layers /work/layers/application/ ./
USER 10001
# The heap follows the container's memory limit; the rest is for threads, classes and buffers.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
# 8078 API; 9078 actuator, never on a public network.
EXPOSE 8078 9078
# Exec form: java gets the stop signal itself.
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
