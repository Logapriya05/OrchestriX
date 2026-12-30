# Load test

How fast one worker node runs workflows, measured with `scripts/load-test.mjs`.

## Summary

| What was measured | Before | After | What changed |
|---|---|---|---|
| Throughput, 300 runs started at once | 460 to 477 runs/min | **2,797 to 3,703 runs/min** | Workers run 4 tasks in parallel and no longer pause between batches |
| 95th percentile run time, same test | 35.3 to 36.5 s | **3.3 to 4.6 s** | Same change |
| Throughput, 2,000 runs started at once (median of 5) | 3,580 runs/min | **4,762 runs/min** | A faster query for claiming the next task |
| Slowest of those five bursts | 1,542 runs/min | **4,518 runs/min** | Same change |
| Time until another worker takes over a killed worker's task (8 s lease) | 27 s | **8 to 11 s** | Each background job has its own thread |

- **Setup:** one worker node, workflows of 4 tasks, on a 4 vCPU cloud container with a fast disk. The tasks do almost no work, so
  the throughput and run time rows show the engine's own speed. Bursts of 300 and of 2,000 are different tests, so compare
  each row only with itself. The limit on starting runs was raised for the 2,000 bursts. The 27 s is a single measurement.
- **Correctness:** every run in the load tests completed, and no task ran more than once.
- **What changed in the query:** with a long queue, it could compare every waiting task with every running workflow to pick one.
  [How it was found and fixed](claim-query.md).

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
measured on 2026-12-23 on the same machine: 4 vCPUs, 15 GB RAM, one backend with 4 worker slots, PostgreSQL 16 with default
settings, and the run-start limit raised. "Before" is `main` at 33e9274; "after" is the same code plus the fix. The load was
2,000 runs at once, five times per version. Three of the five used a fresh database each, alternating between versions; the
other two ran back to back after the smaller loads.

| 2,000 runs at once | Before: median (range) | After: median (range) |
|---|---|---|
| Throughput, runs/min | 3,580 (1,542 to 4,381) | 4,762 (4,518 to 6,651) |
| Time per claim | 2.32 ms (1.56 to 26.7) | 0.11 ms (0.11 to 0.11) |
| p95 latency | 23.7 s (21.3 to 60.8) | 16.2 s (13.0 to 17.2) |

- **The main gain is the worst case.** Before, one burst in five hit the worst plan and took 78 s to drain. After, the slowest
  took 27 s. The median rose by a third.
- **Small queues are unchanged.** 300 runs at once: 3,020 and 4,121 runs/min before, 3,194 and 4,337 after. Steady 1,800
  runs/min: p95 363 ms before, 375 ms after, which is within normal variation.
- **The claim now takes the same time in every test.** What limits throughput next has not been measured.

Every run completed and no task ran more than once.

Not in the table: a first version of the fix, with only the new index and the subquery. PostgreSQL could still sort the waiting
tasks right after a burst, and its median was 3,639 runs/min against 3,230 for `main` in the same session. Three `main` runs from that
session (3,089 to 3,230) are left out as well. The same first version measured higher on an earlier `main` (5bdf4f8): 4,171 before and
5,888 after. Absolute numbers move that much between sessions, so compare only figures from the same table.

## Again on Spring Boot 4.2.1

Measured on 30 December 2026 to check that the upgrade (ADR-050) did not make the engine slower. "Before" is the code at 83af433 on Spring Boot 3.5.16, "after" the upgraded code. Two fresh
databases per version, alternating, each warmed up with 100 runs. A 4 vCPU cloud container; PostgreSQL 16 ran in Docker this time, one backend (`-Xmx1g`) with 4 worker slots.

| Load | Before: both results | After: both results |
|---|---|---|
| 300 runs at once, runs/min | 2,483 and 2,502 | 2,752 and 2,692 |
| p95 latency | 5.0 and 4.9 s | 4.5 and 4.6 s |
| 2,000 runs at once, runs/min | 3,894 and 3,836 | 4,358 and 4,062 |
| p95 latency | 19.4 and 20.0 s | 17.9 and 17.8 s |

The upgrade did not make it slower. Two results per version are too few to call it faster. All 9,600 runs completed and no task ran more than once.
The older tables above come from other sessions with another PostgreSQL setup, so do not compare the numbers.

## Run it yourself

Use a local backend only. The script refuses any other host.

```bash
node scripts/load-test.mjs --burst 100                 # warm up
node scripts/load-test.mjs --burst 300
node scripts/load-test.mjs --rate 300 --seconds 45
```

Starting runs is limited to 3,000 per minute and workspace. For larger tests, start the backend with `ORCHESTRIX_RUNS_PER_MIN=100000`.
