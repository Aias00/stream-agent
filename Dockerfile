# syntax=docker/dockerfile:1
FROM node:22.23.3-bookworm-slim AS web-build
WORKDIR /build
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --include=dev
COPY frontend ./frontend
COPY examples/repo-triage/ui ./examples/repo-triage/ui
COPY src/main/resources/task-lifecycle.json ./src/main/resources/task-lifecycle.json
COPY src/main/resources/static ./src/main/resources/static
COPY scripts/collect-web-licenses.mjs ./scripts/collect-web-licenses.mjs
RUN npm run build:web

FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
COPY --from=web-build /build/target/frontend-dist ./target/frontend-dist
RUN --mount=type=cache,target=/root/.m2 mvn -B -Dfrontend.skip=true -Dmaven.test.skip=true package

FROM docker:27.5.1-cli AS docker-client

FROM eclipse-temurin:21-jre-noble AS runtime-base
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 agent && useradd --uid 10001 --gid 10001 --no-create-home agent \
    && mkdir -p /app/data/audio && chown -R 10001:10001 /app
WORKDIR /app
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError" \
    SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=8080 \
    MANAGEMENT_SERVER_PORT=8081 \
    MANAGEMENT_SERVER_ADDRESS=127.0.0.1
EXPOSE 8080 8081 9090
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=6 CMD curl -fsS "http://127.0.0.1:${MANAGEMENT_SERVER_PORT}/actuator/health/readiness" || exit 1
ENTRYPOINT ["java","-jar","/app/app.jar"]

# CI can reuse the artifact already verified by Maven; the default stage builds from source.
FROM runtime-base AS packaged
COPY --chown=10001:10001 target/stream-agent-0.1.0-SNAPSHOT.jar /app/app.jar

# Optional trusted broker image. Point its CLI at a dedicated TLS-protected Docker daemon.
FROM runtime-base AS sandbox-worker
COPY --from=docker-client /usr/local/bin/docker /usr/local/bin/docker
COPY --from=build --chown=10001:10001 /build/target/stream-agent-0.1.0-SNAPSHOT.jar /app/app.jar

FROM runtime-base AS runtime
COPY --from=build --chown=10001:10001 /build/target/stream-agent-0.1.0-SNAPSHOT.jar /app/app.jar
