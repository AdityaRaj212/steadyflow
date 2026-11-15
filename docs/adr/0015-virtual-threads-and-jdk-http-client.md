# 0015. Virtual threads for step execution, JDK HttpClient for delivery

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Deliveries spend most of their time waiting on the network. A worker should handle many in flight without one OS thread each, and without adding an HTTP client dependency. Outbound requests need connect and request timeouts, and must not follow redirects (ADR 0018). See [design.md](../design.md), D13.

Verified:
- Java 21 `HttpClient.Builder`: without `followRedirects`, "newly built clients will use a default redirection policy of NEVER". `connectTimeout` raises `HttpConnectTimeoutException`.
- `HttpRequest.Builder.timeout` raises `HttpTimeoutException`. "The effect of not setting a timeout is the same as setting an infinite Duration", so a timeout must always be set.
- PostgreSQL JDBC driver 42.6.0 changelog: "replace the usages of synchronized with ReentrantLock". Boot 4.1.2 manages 42.7.14.
- Spring Boot 4.1: `spring.threads.virtual.enabled` switches the auto-configured task executor and scheduler to virtual threads.

## Options considered

1. **Virtual threads behind a semaphore (`max_in_flight`), with `java.net.http.HttpClient`.**
2. **A fixed pool of platform threads**: works, but each waiting delivery holds an OS thread, so concurrency stays low.
3. **Reactive (WebClient/WebFlux)**: a different programming model and a heavier stack, for no gain here.
4. **Apache HttpClient or OkHttp**: extra dependencies for features we don't need.

## Decision

Option 1. Each claimed task runs on its own virtual thread, bounded by `max_in_flight` permits. The claim asks for at most the number of free permits. One shared `HttpClient` with a connect timeout. Every request gets a request timeout and a response-size cap.

## Consequences

- No transaction is open during HTTP calls (ADR 0004), so the database pool stays small while hundreds of deliveries wait.
- **Pinning.** On Java 21, a virtual thread blocked inside `synchronized` holds its carrier thread (fixed in JDK 24 by JEP 491). The JDBC driver no longer uses `synchronized`. Our own code must not block inside `synchronized`, and HikariCP is checked for pinning under load in milestone M3.
- If Spring Boot 4.1's `InetAddressFilter` turns out to be the better SSRF control, delivery would move to Spring's JDK-backed client builder (ADR 0018).
