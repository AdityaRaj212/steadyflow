# 0001. Record architecture decisions

- Status: Accepted
- Date: 2026-10-31

## Context

steadyflow involves several decisions with real trade-offs (for example how workers claim work, how retries are scheduled, how failures are isolated). The reasoning behind them is easy to lose, and later changes need to know why earlier choices were made.

## Options considered

1. **No written record**: no overhead, but reasoning is lost and decisions cannot be reviewed.
2. **Free-form design document only**: captures the current design, but not the alternatives rejected or how decisions changed over time.
3. **Architecture Decision Records (ADRs)**: one short, numbered file per significant decision, kept in the repository next to the code.

## Decision

Use ADRs, following the structure in [0000-template.md](0000-template.md): Context, Options considered, Decision, Consequences.

- Files live in `docs/adr/` and are named `NNNN-short-title.md`, numbered sequentially.
- One ADR per significant decision.
- An accepted ADR is never edited. To change a decision, write a new ADR that supersedes it, and update only the old ADR's status line to point at the new one.

## Consequences

- Decisions and their rejected alternatives are reviewable in version control.
- Small overhead for each significant decision.
- The decision history is append-only, so reading ADRs in order shows how the design evolved.
