# How the claim query was slow, and the fix

A worker claims one task at a time: the oldest one that may run. With thousands of tasks waiting, this query took most of
the database's time. To see it yourself, run `scripts/claim-plan.sql` (instructions are at the top of the file). It prints the
plans below and keeps no data.

## The old query

```sql
SELECT c.id
FROM task_executions c
JOIN workflow_executions e ON e.id = c.execution_id
WHERE e.status = 'RUNNING' AND e.deadline_at > now()
  AND (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
ORDER BY c.id
LIMIT 1
FOR UPDATE OF c SKIP LOCKED
```

Its plan with 2,000 tasks waiting, shortened:

```
Limit (rows=1)
  LockRows
    Sort (Sort Key: c.id)
      Nested Loop (rows=2000)
        Rows Removed by Join Filter: 1999000
        Index Scan using idx_tasks_claimable on task_executions c        (rows=2000 loops=1)
        Index Scan using idx_executions_deadline on workflow_executions e (rows=1000 loops=2000)
Execution Time: 369.731 ms
```

Read it from the innermost lines outwards. `rows` is what a step returns each time it runs, and `loops` is how often it runs.

1. **It reads all 2,000 waiting tasks.** The index holds them by status, not by id, so the oldest could be anywhere.
2. **For each task it walks through the running runs until it finds the right one.** That is 2,000 x 1,000 on average, about
   2 million comparisons. Twice the queue means four times the work.
3. **`Sort` needs every row before it can return the first.** That is why `LIMIT 1` saves nothing.

### Why PostgreSQL chose this

The planner decides from statistics about each table, and those are refreshed in the background. Right after a burst they still
said that almost nothing was waiting. For two or three rows this plan is fine. For 2,000 it is very slow. This also explains why the
load test was sometimes fast and sometimes slow with the same code.

## The fix

**1. An index in the order the query needs** (migration V9, replacing the old index):

```sql
CREATE INDEX idx_tasks_claim_order ON task_executions (id) WHERE status IN ('READY', 'RETRY_WAIT');
```

It is a partial index: only waiting tasks are in it, already in id order. It stays small however many finished tasks there are.

**2. A check per task instead of a join:**

```sql
WHERE (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
  AND (SELECT e.status = 'RUNNING' AND e.deadline_at > now()
       FROM workflow_executions e WHERE e.id = c.execution_id)
```

PostgreSQL does not turn a subquery that returns a single value into a join, so the bad plan is no longer possible. For each
candidate task it looks up one run by primary key.

**3. No sorting in the claim transaction:**

```sql
SET LOCAL enable_sort = off;
SET LOCAL enable_bitmapscan = off;
```

With only the first two changes, a repeated load test still showed about 1.8 ms per claim right after a burst. PostgreSQL still
believed that two or three tasks were waiting, and for so few it is just as cheap to collect them all and sort them. These
settings rule that out. `SET LOCAL` ends with the transaction, so no other query is affected.

The `UPDATE` around the query had the same problem: it read every waiting task to find the chosen one. It now looks it up
with `WHERE t.id = (SELECT id FROM candidate)`. The test in `ClaimQueryIT` found this one.

The new plan:

```
Limit (rows=1)
  LockRows
    Index Scan using idx_tasks_claim_order on task_executions c (rows=1)
      SubPlan 1
        Index Scan using workflow_executions_pkey on workflow_executions e (rows=1)
Execution Time: 0.058 ms
```

There is no `Sort`. It reads the first entry, checks its run, and stops.

The result is the same as before: the same task is picked. The row lock and the status check in the `UPDATE` still keep two workers from
taking the same one, `SKIP LOCKED` lets the second worker take another task instead of waiting, and `ClaimQueryIT` checks both the choice and the plan.

## Results

2,000 runs at once, five times per version: median 3,580 to 4,762 runs per minute, and the worst case 1,542 to 4,518. One claim took
0.11 ms in every test. Small queues did not change. Setup and all numbers: [load-test.md](load-test.md).

## Questions to be ready for

**How was it found?** With a load test. Throughput fell as the queue grew, so `pg_stat_statements` was used to see which
statement took the time, and `EXPLAIN (ANALYZE, BUFFERS)` to see why.

**Why not just add the index?** That was tried first, next to the old index and with the join kept. The planner did not use it.

**Why not run `ANALYZE` more often?** It would help until the next burst arrives between two runs. The query should not depend on it.

**Isn't turning planner settings off a hack?** It would be for the whole database. Here it covers one short transaction whose best
plan is known: read an index in order and stop. The cost is one more round trip per claim, and the plan has to be checked again
if the query changes, which the test does.

**Why is throughput only a third better when the query is about 20 times faster?** The query was only part of the work. Each task
also writes its state, an audit row and an outbox row.
