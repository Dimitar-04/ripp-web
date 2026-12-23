FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /build

COPY ripp-web-backend/pom.xml ./
COPY ripp-web-backend/src/ ./src/
RUN mvn --batch-mode --no-transfer-progress package

FROM eclipse-temurin:25-jre-noble
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir /app/data \
    && chown 10001:10001 /app/data

COPY --from=build /build/target/ripp-web-backend-*.jar ./ripp-web.jar
COPY --from=build /build/target/dependency/ ./dependency/
COPY ripp-web-frontend/public/ ./public/

ENV RIPP_WEB_BIND_HOST=0.0.0.0 \
    RIPP_WEB_PORT=7080 \
    RIPP_WEB_DB_PATH=/app/data/registry.db \
    RIPP_WEB_FRONTEND_DIR=/app/public

USER 10001:10001
EXPOSE 7080
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s \
    CMD curl --fail --silent --show-error --max-time 4 "http://127.0.0.1:${RIPP_WEB_PORT}/health" || exit 1

CMD ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/ripp-web.jar"]
