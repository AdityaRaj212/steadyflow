# 0018. Outbound URL policy against server-side request forgery

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Tenants supply the URLs we send requests to. An attacker could register an endpoint pointing at our internal network, such as a cloud metadata address or a local database port. This is server-side request forgery (SSRF). Requirements section 3 sets the policy: http and https only; refuse loopback, private and link-local addresses after DNS resolution; an allowlist for development and tests; no redirects; timeouts and a response-size cap. See [design.md](../design.md), section 6.5.

Verified:
- Java 21 `HttpClient` never follows redirects unless configured to.
- The `Host` header is restricted ("connection, content-length, expect, host, and upgrade" cannot be set by user code without a property that is "intended for testing and not for real-world deployments").
- Spring Boot 4.1 documents an `InetAddressFilter` that "will only allow outgoing calls to addresses that match the filter", applied through `HttpClientSettings` to Spring's client builders, including the JDK-based one. It "only filters IP addresses" and does not cover calls made through a proxy. The docs don't say whether it checks the address actually connected to.
- The Standard Webhooks spec recommends routing webhook traffic through a filtering proxy or an isolated subnet.

## Options considered

1. **Check in the application**: resolve the hostname and reject loopback, private, link-local, unspecified, IPv6 unique-local (`fc00::/7`) and carrier-grade NAT (`100.64.0.0/10`) addresses. Check when the endpoint is saved and before each send. Never follow redirects.
2. **Spring Boot 4.1 `InetAddressFilter`** on a JDK-backed Spring client.
3. **A filtering egress proxy** (such as smokescreen) **or an isolated network for workers**: the strongest protection, but adds infrastructure beyond the project's scope.

## Decision

Option 1 now. In milestone M4, a test checks whether option 2 blocks a hostname that resolves to a private address *at connection time*. If it does, option 2 replaces the check performed just before each send, and a new ADR records the change. The allowlist (`outbound.allowlist`) is for development and tests only.

## Consequences

- **Known limitation (DNS rebinding)**: our check and the HTTP client's own DNS lookup can get different answers. Connecting by IP with a `Host` header isn't practical with the JDK client, so the gap stays documented unless option 2 closes it.
- Production deployments should add option 3. This is noted in the README.
- The address classification is a pure function with a table-driven unit test covering IPv4 and IPv6 cases.
