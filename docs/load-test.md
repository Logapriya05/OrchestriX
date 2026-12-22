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

## The bottleneck

The worker is asleep most of the time. `WorkerScheduler.poll()` runs at most 20 tasks and then waits 500 ms, even when
more tasks are ready. In the repeated burst, 30.1 s of the 37.6 s between the first and last task went to 59 of these pauses and
7.5 s to work. The median gap between finished tasks was 5.6 ms.

To check this without changing code, the same tests ran with `ORCHESTRIX_WORKER_POLL_MS=1`:

| Load | Runs | Throughput | p50 | p95 | p99 |
|---|---|---|---|---|---|
| Burst: 300 runs at once | 300 | 1,680 runs/min (112 tasks/s) | 6.2 s | 8.4 s | 8.6 s |
| Steady 600 runs/min for 20 s | 200 | keeps up | 28 ms | 40 ms | 45 ms |

That setting is an experiment, not the fix: an idle worker would query the database hundreds of times per second.
The fix is still to be made.

## Run it yourself

Use a local backend only. The script refuses any other host.

```bash
node scripts/load-test.mjs --burst 100                 # warm up
node scripts/load-test.mjs --burst 300
node scripts/load-test.mjs --rate 300 --seconds 45
```
