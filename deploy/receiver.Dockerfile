# syntax=docker/dockerfile:1
# The test receiver (chaos module, design.md section 6.6): a JDK-only webhook receiver that verifies
# signatures and records deliveries. For local and test stacks only. Build from the repository root:
#   docker build -f deploy/receiver.Dockerfile .

FROM eclipse-temurin:21.0.13_9-jdk-noble AS build
# See deploy/Dockerfile: the Maven Wrapper needs unzip to fetch the checksummed .zip.
RUN apt-get update \
    && apt-get install -y --no-install-recommends unzip \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -q -pl chaos package -DskipTests

FROM eclipse-temurin:21.0.13_9-jre-noble
RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin receiver
WORKDIR /app
COPY --from=build /src/chaos/target/chaos-*.jar receiver.jar
USER receiver
EXPOSE 9000
ENTRYPOINT ["java", "-jar", "/app/receiver.jar"]
