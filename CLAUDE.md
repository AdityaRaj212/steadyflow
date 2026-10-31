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

## Documentation and claims

- Never invent benchmark, latency or accuracy numbers. Report only what scripts in this repository measure.
- Do not document a feature as existing until it does.
- Keep README.md current, including its status line and roadmap.
