# Engineering conventions

steadyflow is a durable workflow engine with a multi-tenant webhook delivery service (Java 21, Spring Boot, PostgreSQL). See [README.md](README.md) for scope and [docs/requirements.md](docs/requirements.md) for requirements.

## Process

Work in strict phases. Do not start a phase until the owner says "approved".

- **Phase 0, Requirements**: restate the goal; list functional and non-functional requirements (scale, latency, failure, security), non-goals and open questions. Ask about anything unclear. Stop for approval.
- **Phase 1, System design**: write `docs/design.md` covering context, components, data model, main flows, failure modes and Mermaid diagrams. Record the alternatives rejected for each major choice. Stop for approval.
- **Phase 2, ADRs and plan**: one ADR per significant decision, then `docs/plan.md` with milestones, each with tasks, acceptance criteria and a test plan, ordered so something runs end to end early. Stop for approval.
- **Phase 3, Build**: one milestone at a time. Do not write implementation code before this phase.

If a design assumption breaks, stop, say so, and write a new ADR instead of silently changing course.

## ADRs

- Location: `docs/adr/NNNN-title.md`, numbered sequentially, using `docs/adr/0000-template.md`.
- Sections: Context, Options considered, Decision, Consequences.
- Never edit an accepted ADR. Supersede it with a new one.

## Code and tests

- Write tests first or alongside the code, never after the fact.
- Make small, focused commits.
- Prefer simple, boring technology unless an ADR justifies otherwise.
- Ask before adding any dependency.

## Design and maintainability

- Apply SOLID where it reduces coupling or makes code easier to test. Do not add abstractions for hypothetical needs; an interface should have a real boundary or a second implementation, including a test double.
- Keep the workflow engine independent of webhook delivery. The engine must not depend on webhook-specific code or data structures.
- Keep business logic out of controllers. Keep SQL and persistence details behind repository classes.
- Inject dependencies through constructors. Do not use field injection or mutable global state.
- Keep transactions short. Never hold a database transaction open during a network call.
- Assume every job can run more than once, and make state transitions safe to retry.
- Do not swallow exceptions. Handle them or propagate them with useful context.
- Make timeouts, retry limits, lease durations, and similar values configurable. Do not hard-code secrets.
- Log state transitions and failures with workflow, tenant, and delivery IDs. Never log secrets or webhook signing keys.
- Change the database schema only through versioned migrations.
- If a rule conflicts with simplicity, raise the tradeoff instead of adding complexity silently.

## Documentation and claims

- Never invent benchmark, latency or accuracy numbers. Report only what scripts in this repository measure.
- Do not document a feature as existing until it does.
- Keep README.md current, including its status line and roadmap.
