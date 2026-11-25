# syntax=docker/dockerfile:1
# One image for every role (ADR 0003). Build from the repository root:
#   docker build -f deploy/Dockerfile .
# Docker Compose does this for you (deploy/docker-compose.yml).

# --- Build stage: compile and package with the Maven Wrapper. ---
FROM eclipse-temurin:21.0.13_9-jdk-noble AS build
# Without unzip the Maven Wrapper silently downloads the .tar.gz instead of the .zip, which then fails
# the pinned distributionSha256Sum (it is the checksum of the .zip).
RUN apt-get update \
    && apt-get install -y --no-install-recommends unzip \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
# Tests run on the host with `./mvnw verify`; they need Docker for Testcontainers, which the build stage lacks.
# The cache mount keeps downloaded dependencies (and Maven itself) between builds.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -q -pl webhook-service -am package -DskipTests

# --- Runtime stage: JRE only, non-root user. ---
FROM eclipse-temurin:21.0.13_9-jre-noble
RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin steadyflow
WORKDIR /app
COPY --from=build /src/webhook-service/target/webhook-service-*.jar app.jar
USER steadyflow
# 8080: the API. 8081: health and metrics (ADR 0026), unauthenticated, so never publish it to the internet.
EXPOSE 8080 8081
# Exec form makes java PID 1, so it receives SIGTERM directly and can shut down gracefully.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
