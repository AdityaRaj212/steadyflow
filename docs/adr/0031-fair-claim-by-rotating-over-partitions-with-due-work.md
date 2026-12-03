# 0031. Fair claiming: split each claim between the partitions with due work, then fill oldest first

- Status: Accepted
- Date: 2026-12-02
- Supersedes the claim design in [ADR 0013](0013-tenant-fairness-oldest-first-with-optional-round-robin.md), option 2. ADR 0013's other decisions stand: oldest-first for the Must, and the ready-tenant queue as the path beyond the approved scale.

## Context

F-14 (Could) asks that one busy tenant can't starve others. Requirements section 3 sets the target: while one tenant sends 10× the others' rate, a quiet tenant's p95 delivery latency stays within 2× of its solo baseline. The engine claims oldest first, so a backlog from one tenant delays everyone. The M7 `noisy-tenant` scenario measured the effect: with one tenant at 25× for 30 s, the quiet tenants' p95 was 59.5× their control phase's (median of 3 runs; README, Measured results).

ADR 0013 chose option 2 for F-14: a `partition` table ordered by `last_served_at`, and a claim that takes up to K due tasks from each of the least recently served partitions, with `FOR UPDATE SKIP LOCKED` inside a `LATERAL` subquery. It asked for a test first, to confirm PostgreSQL accepts that form and to measure its cost. I ran that test in a throwaway PostgreSQL 18.7 container. The tables were copies of `engine.task` with its two indexes, plus D11's `partition` table.

1. **PostgreSQL accepts the form.** `FOR UPDATE SKIP LOCKED` inside the `LATERAL` subquery locks the rows it returns. Eight sessions each claimed 150 times at once, each claim in its own transaction: 1,215 tasks were claimed and none twice.
2. **Idle tenants break it.** With 1,000 partitions, 10 of them with tasks and 990 idle (a row in `partition`, no tasks), the claim of the 16 least recently served partitions claimed nothing. Idle partitions are never served, so they stay least recently served and fill every probe window. This is the M7 `many-tenants` setup, which the stack already handles today.
3. **Filtering to partitions with due work costs a probe per partition.** Adding `WHERE EXISTS (a due task)` fixes item 2, but the plan scans the whole `partition` table and probes the task index once per row: 1,000 probes per claim, growing with all tenants, not active ones.
4. **One task per partition per claim caps a lone busy tenant.** In the race of item 1, once the quiet tenants were drained, each claim got at most one of the noisy tenant's tasks. 1,200 claims took 1,215 tasks in all. With K larger, the cap moves but stays, and a large K gives the burst back to the noisy tenant.
5. **The task table already knows which partitions have work.** `task_partition_run_at_idx` on `(partition_key, run_at)` exists since V2. A recursive query that skips from one `partition_key` to the next visits only partitions that have a task row. With the 1,000 partitions of item 2, it took 11 steps and found the 10 busy partitions, and no `partition` table was needed.
6. **Having a task row is not having due work.** A partition's only tasks can be delayed steps (ADR 0006), deliveries held by an open circuit (ADR 0030), or tasks leased by a worker, whose `run_at` is the lease expiry. With 20 partitions whose only task was due the next day, and one partition after them with 5 due tasks, a pass that took one due task from each of the first 16 partitions with a task row claimed nothing. Carrying each partition's oldest `run_at` along the recursion of item 5, and keeping only partitions where it is due, claimed from the due partition. It used the same 21 index searches (one per partition with a task row, plus the first) and 46 shared buffer hits. The oldest `run_at` is the first index entry for each key, the one the skip reads anyway.

So two of option 2's assumptions don't hold: that a `partition` table is a cheap way to find who has work, and that K tasks per partition is enough on its own.

The first version built from this ADR took **one** due task per partition per claim, then filled the rest oldest first. Load runs on 2026-12-02 showed two more things:

7. **One slot per partition per claim made quiet tenants worse off than oldest first.** `noisy-tenant` at 25× for 30 s (`loadtest/results/20261202T141734Z-noisy-tenant/`): the quiet tenants' p95 in the burst was 8.31 s, 83.4× their control phase (median of 3 runs, 80.0 to 96.0), against 59.5× with oldest first. Their p50 was 4.0 s, close to the noisy tenant's 5.0 s. A busy worker claims many slots at a time (item 8), and with 64 free slots and 11 partitions due, each quiet tenant got 1 and the fill pass gave the other 53 to the oldest tasks, the noisy tenant's. Each quiet tenant needs 40 tasks/s (20 events/s, 2 endpoints each). While backed up they were served at about 29 to 31 tasks/s (run 1: 11,642 deliveries in 30 + 9.7 s across 10 tenants; run 3: 11,900 in 30 + 8.6 s). The rest queued as the newest work, behind the noisy tenant's backlog. This is inferred from the measured latencies and rates; the claim sizes themselves weren't measured then, which is why the meter below is added.
8. **A full worker backed off as if idle.** `Worker.pollOnce` returned 0 when no permit was free, and the poll loop treated that like an empty claim: it slept, doubling the pause from `poll-interval-min` (100 ms) to `poll-interval-max` (2 s). So a saturated worker claimed only a few times a second, each time for every permit freed while it slept. A test with one permit and 2 s steps measured 1.12 s between one step's end and the next one's start. This predates F-14 and affects every scenario, not only fairness.

## Options considered

1. **Keep oldest first** (no F-14). It meets the Must (S-9), as measured, but quiet tenants wait out any burst.
2. **ADR 0013's option 2 as designed**: `partition` table, least recently served, K per partition. Rejected on items 2 to 4. It also adds a write to every workflow start (to make the `partition` row exist) and an update of `last_served_at` on every claim, which workers contend on.
3. **Option 2 plus `EXISTS`**: correct, but each claim costs a probe per tenant, idle ones included (item 3), and it keeps option 2's writes and the cap of item 4.
4. **Split each claim between the partitions with due work, then fill the remaining slots oldest first.** No new table, no migration and no writes besides the claim itself. Cost follows the number of partitions with tasks, not all tenants. Work-conserving: free slots never go unused while tasks are due.
5. **A ready-tenant queue** (ADR 0013's option 3). The design for thousands of *active* tenants. Not needed at the approved 10 to 50, and it has to be kept accurate on every task insert.
6. **Weighted fair queuing or per-tenant quotas.** More than F-14 asks for.

Within option 4, these were rejected:
- **Pick from every partition with a task row, and always run the fill pass when the fair pass claims fewer than `free`** (item 6). No stall, but an idle worker sends two statements per poll instead of one. And the slots spent on partitions with nothing due go to oldest first, which is the noisy tenant.
- **Move the cursor past every partition visited, not only those served** (item 6). Successive claims walk past the partitions with nothing due, so the stall becomes a delay of up to `ceil(partitions with tasks / free)` polls. After empty claims an idle worker backs off to `poll-interval-max`, so that delay could be seconds, and the cursor rule is harder to explain.
- **One task per partition per claim** (item 7). Built and measured: it caps each partition at one task per claim, whatever the claim's size, so a quiet tenant busier than the claim rate queues behind the noisy one.
- **A fixed K per partition** (ADR 0013). A small K has item 7's cap, a large K gives a burst back to the noisy tenant when few partitions are due. An even split is K = `free / partitions`, which adapts to both.
- **Keep the back-off, and only split claims evenly** (item 8). Fairness would work within each claim, but claims would stay large and rare, and every scenario would keep up to 2 s of avoidable delay while a worker is full.

## Decision

Option 4. A worker's claim of up to `free` tasks becomes two statements, each a transaction of its own:

1. **The fair pass.** A recursive query skips along `task_partition_run_at_idx` and returns, for every `partition_key` with a task row, its oldest `run_at`: the first index entry for that key (`ORDER BY partition_key, run_at LIMIT 1`). The pass keeps the partitions whose oldest `run_at` is at most `now()`, orders them as a rotation that starts after the worker's cursor (`ORDER BY key <= :after, key`), and takes the first `free`. Each of those partitions gets a share of `ceil(free / partitions)`: up to that many of its oldest due tasks, locked with `FOR UPDATE SKIP LOCKED` in a `LATERAL` subquery. The candidates are dealt out in turns (every partition's oldest, then every partition's second, and so on) and the first `free` are claimed exactly as today: same lease, fencing token, attempt count and `RETURNING`. Rounding up locks at most one row per partition more than `free`; those stay locked until the statement's transaction ends.
2. **The fill pass**, only if the fair pass claimed at least one task but fewer than `free`, which happens when some partitions have fewer due tasks than their share. This is today's oldest-first claim, for the slots left. Tasks the fair pass claimed already have a future `run_at`, so the fill pass can't take them again.

If the fair pass claims nothing, either no partition has a due task, so the fill pass would find nothing too, or every due task in the window was locked by another claim at that moment, which the next poll retries. Either way the fill pass is skipped, so an idle worker still sends one statement per poll.

**The cursor** is the partition of the fair pass's last turn. Each worker keeps its own in memory, so there is no shared row to contend on. A restarted worker starts from the beginning. With more partitions due than free slots, every share is 1 and successive claims walk the rotation, so every partition with due work is served within `ceil(partitions / free)` claims by that worker. When shares are larger, the partitions that missed the rounding are first in the next rotation.

**A full worker waits for a permit.** The poll loop blocks until a permit is free and then claims at once. Only an empty claim starts the idle back-off. So a busy worker claims as its steps finish, usually a few slots at a time.

**A meter for claim sizes.** `steadyflow.claim.size`, a distribution summary tagged `pass` (`fair`, `fill`), records the tasks each statement claimed, zero included. Its count is the number of statements. The load runs sample it per worker into `claims.csv`.

The engine stays unaware of tenants: `partition_key` is an opaque string, already set on every task (the tenant's ID for webhook runs, `system` for the periodic runs), and the system partition takes its turn like any other. There is no setting to switch fairness off. A regression is reverted in code, with its own ADR.

**Tests**, written with the code, in engine-core and engine-worker against PostgreSQL (Testcontainers):
- one partition with a large, older backlog and several partitions with one due task each: a single claim includes every one of them;
- a claim's slots are split evenly between partitions with due work, and the rounding remainder moves along the rotation;
- a lone partition with a backlog gets the full `free`;
- with more partitions due than `free`, successive claims serve all of them, in rotation;
- partitions with only delayed or leased tasks, sorting before a partition with due work, don't stop that partition from being claimed (item 6);
- partitions without tasks take no slot;
- concurrent claimers never claim a task twice (the S-3 race test, on the new claim);
- each pass records its claim size;
- a full worker starts its next step as soon as a permit is free (item 8).

**Load runs**, 3 each, compared with the M7 results and with the runs of items 7:
- `noisy-tenant` at 25× for 30 s, where oldest first measured 59.5× and one slot per partition 83.4×;
- `noisy-tenant` at 10×, the target's own definition (target: quiet test/control at most 2);
- `many-tenants`, for the claim's cost with 1,000 tenants. Its control phase is the baseline's load, so it also checks for a regression.

## Consequences

- A tenant with due work gets an even share of every claim, whatever another tenant's backlog. The noisy tenant still gets every slot the others leave, so the stack's total throughput doesn't drop.
- The fair pass never spends a slot on a partition with nothing due, so delayed steps and held deliveries can't push out tenants with due work.
- Within a partition the order stays oldest first, and across partitions every partition with due work is visited in turn. So nothing can be starved, and S-9 still holds.
- A busy worker now claims as its steps finish, so it sends more, smaller claims than before, and a claim that finds fewer due tasks than `free` costs two statements. The meter shows how many; the `many-tenants` control phase checks the cost at the baseline's load.
- The fair pass's recursion visits every partition with a task row, due, delayed or leased. At 1,000 such partitions that would be 1,000 index probes per claim, and that is where the ready-tenant queue becomes the next step.
- Fairness is per claim, per worker, not global. Two workers rotate independently, and nothing balances a tenant's share across workers exactly. A tenant gets about an even share of each claim, not a share weighted by its size or a quota.
- Fairness is between partitions, not endpoints. A tenant whose endpoint is down still has its held deliveries come due in its own partition (ADR 0030), so they compete with that tenant's other work, not with other tenants'.
- The `partition` table that design D11 sketched is not built.
