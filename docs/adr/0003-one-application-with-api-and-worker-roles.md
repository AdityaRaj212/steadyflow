# 0003. One application with API and worker roles

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

The engine must not depend on webhook code (CLAUDE.md), yet the process that runs webhook deliveries needs webhook code. The Maven modules are fixed: `engine-core`, `engine-worker`, `webhook-service`, `chaos`, `loadtest`, `deploy`. Requirements Q-9 asked whether the webhook service and the engine are separate deployables. The chaos suite must be able to kill workers without killing the API (S-1). See [design.md](../design.md), D1.

## Options considered

1. **One application, two roles**: `webhook-service` builds a single runnable jar that includes the engine libraries. A setting (`steadyflow.roles=api`, `worker`, or both) chooses what a process runs. Compose runs separate containers per role from one image.
2. **Two applications** (webhook API and webhook worker): needs a seventh module and duplicates almost all configuration.
3. **Engine as a separate server** that calls handlers remotely, as Temporal does: introduces a network protocol between engine and handler code, far beyond this project's needs.

## Decision

Option 1. `engine-core` and `engine-worker` are libraries. `webhook-service` is the only runnable application, and it depends on both. Dependencies point one way only: nothing in the engine modules imports webhook code.

## Consequences

- One image to build. API and worker containers scale and fail independently, which the chaos suite relies on.
- The engine stays reusable: another application could embed it with different workflows.
- Role-specific beans (the poll loop, the REST controllers) must be switched on and off by configuration, which needs a test for each role.
- Deploying an API change also redeploys workers. That is acceptable at this scale.
