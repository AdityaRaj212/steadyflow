# 0022. Requeue resets the retry budget, not attempt numbers

- Status: Accepted (2026-11-18)
- Date: 2026-11-18

## Context

design.md section 5.4 says requeue "inserts a fresh task for the failed step with its attempt count reset". Building milestone M3 showed that taken literally, this conflicts with the schema from M1:

- `task.attempt` is incremented by every claim, and that number identifies the claim. `step_attempt` has `UNIQUE (workflow_id, step_index, attempt)`, and the webhook delivery log stores the same number as `attempt_no`.
- If requeue reset `task.attempt` to 0, the next claim would be attempt 1 again. Inserting its `step_attempt` row would violate the unique constraint, and the history would show two different attempts numbered 1.

What requeue has to achieve is that the step gets `max_attempts` more tries, as F-5 requires.

## Options considered

1. **Reset the counter and drop the unique constraint**: matches the design's wording, but loses the guarantee that one row means one claim, and makes the history ambiguous.
2. **Reset the counter and delete the old attempt rows**: keeps the constraint, but erases the history that explains why the step was dead-lettered.
3. **Keep counting, and record where the current budget began (chosen)**: a new column `task.requeued_at_attempt` holds the attempt number at the last requeue. The retry limit applies to `attempt - requeued_at_attempt`. Attempt numbers continue, for example 1, 2, 3, then 4, 5 after a requeue.

## Decision

Option 3. It needs one column and no change to existing constraints. It also keeps the whole history, and gives the step a fresh budget. Requeue inserts the new task with `attempt = requeued_at_attempt = ` the highest attempt number recorded for the step, so the next claim is that number plus one.

## Consequences

- The step and its handler see continuing attempt numbers. The delivery log reads naturally after a requeue: attempts 1 to 3 failed, attempt 4 succeeded.
- The retry check, and the S-11 check for attempts that never reported back, both use the attempts made since the last requeue, not the raw number.
- Defer and returning a task on shutdown still give an attempt back by decrementing `task.attempt`. Those attempts leave no `step_attempt` row, so the number is reused without breaking the constraint. The webhook delivery log does keep its row for a returned attempt, because the request may have reached the receiver. That row has no outcome and shares its number with the next attempt.
