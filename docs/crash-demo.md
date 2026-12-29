# Worker crash demo

Kill a worker process in the middle of a task and watch the other workers finish everything.

[Video of a real run](demo/worker-crash-recovery.mp4) (about 70 seconds, uncut).

## Run it

You need Docker Desktop, JDK 21, Node 20.12 or newer, and `ORCHESTRIX_DB_PASSWORD` in `.env` ([README](../README.md#run-it-locally)). From the repository folder (the same
command works in PowerShell):

```bash
node scripts/crash-demo.mjs
```

It starts PostgreSQL if needed, builds the backend if needed, starts one API process and three
worker processes, and opens http://localhost:8090. Then:

1. Press **Start 8 runs**. That is 32 tasks.
2. Press **Kill process** on a worker that is busy.
3. Watch its task wait for the lease to run out and move to another worker.

`Ctrl+C` in the terminal stops everything; `docker compose stop db` stops the database. To run it
again, start the script again. The four Java processes use about 1.1 GB of memory together, so on an
8 GB laptop close other heavy programs first.

`node scripts/crash-demo.mjs --auto` does the same without the page, prints the checks and exits
with an error if one fails.

## What is real and what is set up for the demo

- The kill is `SIGKILL` (`TerminateProcess` on Windows). The process cannot clean up or say goodbye.
- Workers are separate operating system processes. They share only PostgreSQL.
- The results come from the stored task states and the audit trail, read through the API.
- Tasks named `demo.wait` do nothing for 3 seconds, so there is time to hit one. This tool exists
  only when `ORCHESTRIX_WAIT_TOOL_ENABLED=true`, which the script sets.
- Each worker runs one task at a time here, so it is easy to see which task a kill interrupts. The normal
  setting is 4.
- The lease is 8 seconds here and 30 seconds by default. With the default, a lost task waits longer
  before another worker takes it.
- Data goes into a separate `crash_demo` schema. To delete it:
  `docker exec orchestrix-db psql -U orchestrix -c "DROP SCHEMA crash_demo CASCADE"`

## How the recovery works

1. A worker claims a task with one `UPDATE` that sets its name and a lease expiry (`TaskClaimer`).
2. When the worker dies, the row stays `RUNNING` with a lease that nobody extends or finishes.
3. Every worker looks for expired leases (`LeaseRecoveryJob`). One of them puts the task back in the
   queue as `RETRY_WAIT` and writes `TASK_LEASE_EXPIRED` to the audit trail.
4. Any living worker claims it again as attempt 2.
5. If the first worker was only slow and reports later, its result is refused, because the lease owner
   and attempt number no longer match (`ExecutionEngine.completeTask`).

**What this does not promise:** the interrupted task starts twice. Its result is recorded once, but
an outside effect of the first attempt, such as a sent message, could happen twice unless the tool
uses its idempotency key. A task on its last attempt when the worker dies is marked `TIMED_OUT`, not retried.

## The bug this demo found

In the first run, the lost task was picked up 27 seconds after the kill, although the lease was 8 seconds.
All scheduled jobs shared Spring's single default scheduler thread, so workers that were busy with the
queue did not look for expired leases until they had finished a batch of tasks. With one thread
per job (`spring.task.scheduling.pool.size`), it took 8 to 11 seconds in four runs.
`SchedulerThreadsIT` guards the setting.
