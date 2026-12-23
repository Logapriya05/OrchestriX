# Load test

How fast one worker node runs workflows, measured with `scripts/load-test.mjs`.

## Setup

- **Workflow:** 4 tasks, `a -> (b, c) -> d`. The tools are in-memory and return at once, so these numbers show the
  engine's own cost (claims, state changes, audit and outbox writes). Real tools would add their own time.
- **Machine:** a cloud Linux container with 4 vCPUs (Intel Xeon, 2.30 GHz) and 15 GB RAM. The load script, one backend
  (`-Xmx1g`, Java 21, one worker, default settings) and PostgreSQL 16 (default settings, `fsync` on) all ran on it.
- **Disk:** very fast; `pg_test_fsync` measured about 0.05 ms per sync. A laptop or a hosted database will be slower.
- **Latency:** `completedAt - createdAt` from the server, so it includes time spent waiting in the queue.
- Each configuration was warmed up with 100 runs first. Measured on 2026-12-22.

## Baseline

| Load | Runs | Throughput | p50 | p95 | p99 |
|---|---|---|---|---|---|
| Burst: 300 runs at once | 300 | 460 runs/min (31 tasks/s) | 19.4 s | 36.5 s | 37.8 s |
| Same burst, repeated | 300 | 477 runs/min (32 tasks/s) | 19.1 s | 35.3 s | 36.5 s |
| Steady 300 runs/min for 45 s | 225 | keeps up | 273 ms | 503 ms | 524 ms |
| Steady 600 runs/min for 40 s | 400 | falls behind (498 runs/min) | 4.2 s | 7.9 s | 8.3 s |

Every run completed and no task ran more than once.

## Bottleneck 1: the worker sleeps between batches

The worker is asleep most of the time. `WorkerScheduler.poll()` runs at most 20 tasks and then waits 500 ms, even when
more tasks are ready. In the repeated burst, 30.1 s of the 37.6 s between the first and last task went to 59 of these pauses and
7.5 s to work. The median gap between finished tasks was 5.6 ms.

To check this without changing code, the same tests ran with `ORCHESTRIX_WORKER_POLL_MS=1`:

| Load | Runs | Throughput | p50 | p95 | p99 |
|---|---|---|---|---|---|
| Burst: 300 runs at once | 300 | 1,680 runs/min (112 tasks/s) | 6.2 s | 8.4 s | 8.6 s |
| Steady 600 runs/min for 20 s | 200 | keeps up | 28 ms | 40 ms | 45 ms |

That setting is an experiment, not the fix: an idle worker would query the database hundreds of times per second.
PR #4 (parallel tasks) removes the pause properly: a worker looks for its next task as soon as one finishes.

## Bottleneck 2: the claim query slows down as the queue grows

Measured on the PR #4 branch (commit ef2cff3), 4 tasks at a time, same machine and workflow:

| Load | Runs | Throughput | p50 | p95 | p99 |
|---|---|---|---|---|---|
| Burst: 300 runs at once | 300 | 2,797 runs/min | 3.4 s | 4.6 s | 4.7 s |
| Same burst, repeated | 300 | 3,703 runs/min | 2.6 s | 3.3 s | 3.3 s |
| Steady 1,800 runs/min for 30 s | 900 | keeps up | 193 ms | 381 ms | 414 ms |
| Burst: 2,000 runs at once | 2,000 | 1,774 runs/min | 49.1 s | 59.9 s | 60.6 s |
| Same burst on a fresh database | 2,000 | 3,261 runs/min | 19.2 s | 25.0 s | 25.6 s |

Every run completed and no task ran more than once.

In the first 2,000-run burst, the query that claims the next task averaged 21 ms per call and 171 s in total across the
parallel workers. The next most expensive statement took 3 s. The claim needs one task, but with a backlog PostgreSQL can
choose a plan that joins every ready task with every running workflow, sorts the result and keeps one row. One captured
plan read 815 ready tasks, discarded 330,893 joined rows and took 178 ms. Whether it picks that plan depends on its table
statistics, which probably explains the spread between the two bursts. An extra index on its own did not help: the
planner did not use it.

## After the fix

Migration V9 and a rewritten claim query (ADR-023, explained in [claim-query.md](claim-query.md)). Both versions were
measured on 2026-12-23 on the same kind of machine: 4 vCPUs, 15 GB RAM, one backend with 4 worker slots, PostgreSQL 16
with default settings. "Before" is `main` at 5bdf4f8. The load was 2,000 runs at once, five times per version. Three of the
five used a fresh database each, alternating between versions; the other two ran back to back after the smaller loads. Three
more "after" runs with plan logging switched on (5,018 to 5,327 runs/min) are left out.

| 2,000 runs at once | Before: median (range) | After: median (range) |
|---|---|---|
| Throughput, runs/min | 4,171 (1,551 to 4,917) | 5,888 (4,093 to 7,336) |
| Time per claim | 2.07 ms (1.01 to 27.5) | 0.11 ms (0.10 to 1.46) |
| p95 latency | 20.8 s (16.8 to 61.6) | 14.3 s (12.5 to 19.7) |

- **The main gain is the worst case.** Before, one burst in five hit the bad plan and took 77 s to drain. After, the slowest
  took 29 s. The median rose by about 40%.
- **Small queues are unchanged.** 300 runs at once: 3,534 and 4,202 runs/min before, 3,322 and 4,826 after. Steady 1,800
  runs/min: p95 376 ms before, 395 ms after, which is within normal variation.
- **What is left:** for a short time after a sudden burst, until PostgreSQL refreshes its statistics, it can still sort the
  waiting tasks. That is the likely cause of the slowest "after" run (1.46 ms per claim).

Every run completed and no task ran more than once.

## Run it yourself

Use a local backend only. The script refuses any other host.

```bash
node scripts/load-test.mjs --burst 100                 # warm up
node scripts/load-test.mjs --burst 300
node scripts/load-test.mjs --rate 300 --seconds 45
```

Starting runs is limited to 3,000 per minute and workspace. For larger tests, start the backend with `ORCHESTRIX_RUNS_PER_MIN=100000`.
