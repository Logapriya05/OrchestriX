# Targets, and how they are measured

OrchestriX has no real users. These targets make its behaviour under load and failures measurable. They were written down before the
tests ran. Results: [reliability-report.md](reliability-report.md). Alerts for them: [runbook.md](runbook.md#when-an-alert-fires).

The test (`scripts/reliability-test.mjs`) runs one API process, three worker processes with four slots each, PostgreSQL 16, Prometheus and a local
stand-in for the AI and email providers, all on **one machine**.

**Load,** fixed by the clock and not by how fast runs finish: 300 standard runs a minute (4 short tasks), 30 slow runs (2 tasks of 4 s, so that something is in progress when a
fault starts), 6 runs with an email and an approval, 6 AI proposals, and one schedule that fires every minute. That is about 1,280 tasks a minute.

| | Target | Measured from | Measured to |
|---|---|---|---|
| **T1 Start** | 99% of runs start their first task within 5 s | The run is accepted (`workflow_executions.created_at`) | The first task of the run is claimed by a worker and starts (`started_at`). Every run of the period counts, also those during faults. Percentiles are nearest-rank over single runs, not averages of averages |
| **T2 API** | At least 99.9% of requests have no server error in normal running | All requests of the test client outside the two minutes after a fault starts | A status of 500 or higher, or no answer. A request with an error counts even if the client's next try works |
| **T3 Safety** | Every accepted run reaches a final state, and no attempt is started twice | The API answered 201 or 200 to the start request | After the load stops and the queue is empty. See the definitions below |
| **T4 Lost worker** | Interrupted tasks start again within 45 s | The worker process gets `SIGKILL` | The next attempt of the same task starts. Only tasks that were running on that worker, may be repeated and have attempts left. 45 s = 30 s lease + 5 s between recovery checks + about 2 s retry delay + reserve |
| **T5 Database** | Workers start tasks again within 30 s | PostgreSQL answers its first query after the restart | The first task that starts after that |
| **T6 Restore** | Ready within 10 minutes, and equal to the backup | The empty database is created | The application answers `UP`. Row counts and a checksum of each table are compared with the **moment of the backup**, not with the database just before it was deleted. What was written after the backup is lost, and is counted |
| **T7 Leaks and slowdown** | No steady growth, and at most 20% slower | Every 30 s for each process: memory of the process, heap, threads, database connections, open files | Slower: the 95th percentile of the duration of standard runs (`completed_at - created_at`), first quiet 30 minutes against the last 30. Growth: the lowest heap value of each 10 minutes, because heap rises until the next collection |

## What counts as a duplicate

- **One attempt** is one task with one attempt number. It must be started exactly once in the audit history.
- **A retry** is a new attempt of the same task with the next number. It is allowed only after an event that ended the attempt before it: the tool reported a temporary error, it took too
  long, or its lease ran out. The test counts retries, their reasons, and retries without a reason. The last number must be 0.
- **This is not "exactly once".** If a worker loses the database, its attempt can still be running while the next attempt starts. The engine refuses the late result
  (`STALE_RESULT_DISCARDED`). An outside system can see two requests, with the same idempotency key.

## What is recorded for each fault

Start and end, when an alert fired and cleared, the time until recovery, failed and repeated client requests, the number of runs and tasks in each state before and after, and at the end the
duplicates, lost runs and runs without an end.

## What these tests cannot show

- **Two hours are an endurance test under one defined load.** They do not prove stability over weeks.
- **One machine.** Separate machines, their networks and clocks, and a failover of PostgreSQL are not covered.
- The provider stand-ins answer the way we expect the real services to answer.
- The alerts appear in Prometheus only. Nobody is told by email or phone.
