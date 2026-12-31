# Operator guide

For the person who keeps OrchestriX running. The demo host hides metrics; the rest applies there too.

## Is it healthy?

| Check | Healthy |
|---|---|
| `GET /actuator/health/liveness` | `UP`. If not, restart the process |
| `GET /actuator/health/readiness` | `UP`. `DOWN` usually means PostgreSQL cannot be reached |
| **Operations** page, worker nodes | Every worker you run is `alive`. The list is the same whichever node answers |
| `orchestrix_workers_alive` | The number of worker nodes you run. 0 means nothing is being processed |
| `orchestrix_tasks_ready` | Goes back to 0. If it only grows, add slots or nodes |
| `orchestrix_lease_recovered_total` | Rarely moves. If it grows, look for the cause ([below](#the-lease-counter-grows)) |
| `orchestrix_outbox_backlog` (Kafka on) | Close to 0. With Kafka off it only counts unsent events, which is normal |
| `orchestrix_outbox_set_aside_total`, `orchestrix_events_dead_lettered_total` | 0 |
| `orchestrix_events_consumer_lag` (Kafka on) | Close to 0. `NaN` means Kafka could not be asked |

### The lease counter grows

`orchestrix_lease_recovered_total` counts expired leases that the recovery job **found**, not tasks it recovered. A recovery that fails is
found and counted again at the next check, every 5 s, and two nodes can count the same lease. The log line `Recovered N expired task lease(s)` has the same limits. So growth
does not prove that workers are dying. Possible causes are a worker that died, was paused or lost the database, and a recovery that keeps failing. Check:

- `orchestrix_workers_alive` and the worker list on **Operations**: is a worker missing?
- the log for `Lease recovery failed for task`: is one task failing again and again?
- the timeline of the run: `TASK_LEASE_EXPIRED`, `TASK_OUTCOME_UNKNOWN` and `TASK_TIMED_OUT` are the recoveries that were really saved.

## When an alert fires

The rules are in `observability/alerts.yml`, and `observability/alerts.test.yml` shows for each one when it fires. After
`docker compose --profile observability up -d` they are on http://localhost:9090/alerts. **Nobody is told by email or phone;** that needs an
Alertmanager with a receiver, which this project does not have. The numbers behind them: [operations-targets.md](operations-targets.md).

Critical means that work has stopped: act now. Warning means: look today.

### OrchestrixDown
**Critical.** A process has not answered Prometheus for 1 minute. The queue numbers come from PostgreSQL, so this also fires when only the database is away, then for every process at once.
1. All processes at once: check PostgreSQL first, then [Database](#database).
2. One process: read the end of its log and start it again. Its tasks move to other workers ([Workers](#workers)).

### NoWorkers
**Critical.** No worker for 1 minute. New runs are accepted but wait. Start one, or check that `ORCHESTRIX_WORKER_ENABLED` is not `false` everywhere. Nothing is lost.

### QueueStuck
**Critical.** Tasks wait, and none has finished for 2 minutes although a worker may be alive.
1. `NoWorkers` or `OrchestrixDown` fires too: start there.
2. Workers are alive: look for `could not` and `failed` in their logs, then restart them one by one.
3. Only a few tasks wait: they may wait for a limit (`RATE_LIMITED`) or a retry. Open the run.

### RunsStartLate
**Warning.** Under 99% of runs started within 5 s in the last 10 minutes. Compare `orchestrix_worker_slots_busy` with `orchestrix_worker_slots_total`. All busy: add slots or a worker, and keep the
slots below the database pool size. Not busy: look for `ConnectionPoolFull` or `LeasesExpired`.
The metric counts every first step, not every run. After a person's retry, a step that never ran before counts from the first start of the run, so one retry in a quiet workspace can cause this alert.

### ApiErrors
**Warning.** More than 0.1% of requests ended with a server error in the last 10 minutes, and at least 5. A 503 means that the database was away. A 500 is a defect: search the log for `Unhandled error`.
It cannot see errors from a time when the metrics could not be read for about 9 minutes or longer, or from before the first measurement of a new process. After a long `OrchestrixDown`, read the log of the API too.

### LeasesExpired
**Warning.** At least one lease ran out: a worker died, was paused or lost the database. See [the lease counter](#the-lease-counter-grows), then **Operations** for failed runs.

### ConnectionPoolFull
**Warning.** Threads have waited for a database connection for 2 minutes. With Kafka on, first check that the broker answers ([known defect](#the-broker-cannot-be-reached)). Otherwise lower
`ORCHESTRIX_WORKER_CONCURRENCY` or raise `ORCHESTRIX_DB_POOL_SIZE`; all processes together must stay below `max_connections` of PostgreSQL.

### SchedulesFail
**Warning.** A schedule was due but could not start its workflow. The **Schedules** page shows the reason, for example that its creator lost access. It tries again at its next time.

### AiProviderPaused
**Warning.** Calls to the AI provider failed again and again, so new ones are refused for 30 s at a time (`CIRCUIT_OPEN`). Read `error_category` in `ai_requests`. Workflows that are already saved are not affected.

### EventsNeedAPerson
**Warning,** Kafka only. See [set aside](#an-outbox-event-was-set-aside) and [dead-letter topic](#events-in-the-dead-letter-topic).

## Follow one run through the logs

Every line written while a task runs carries the run, task and attempt:
`[run=42 task=notify attempt=1]`. Search for `run=42`. In the `demo` profile the log is JSON, with the
field `executionId`. With a collector (`docker compose --profile observability up -d` and
`MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT=http://localhost:4318/v1/traces`), Jaeger on port 16686 shows the request
and its tasks as one trace; search for the tag `orchestrix.execution_id=42`. The timeline on the run page shows the same story from the database.

## A run failed

1. Open **Operations**, then the run. The red text names the task and the reason.
2. Open **History** under Attempts to see every try, its worker and its error.
3. Look up the code in [failure-modes.md](failure-modes.md).
4. Press **Retry failed tasks** when the cause is gone. Finished tasks are kept. Approvals are asked again.

### `OUTCOME_UNKNOWN`: nobody knows whether a step that must not run twice has happened

Its worker died, or could not save the result because the database was down. The step may or may not have happened. Check the outside system first, and make sure that the old worker is stopped or has finished: a worker that
was only paused can still start the step after the run has failed. If it did **not** happen, retry the
run. If it did, do not retry; start the remaining work as a new run.

### `PROVIDER_UNAVAILABLE`: the email service was slow or away

The task has used up its attempts. When the service works again, press **Retry failed tasks** and approve again. The retry sends the same key, so a service that already has the email does not
send a second one. In the two-hour test the provider had already received all 25 of these emails. No alert reports failed runs: look at **Operations** after an outage.

### `DELIVERY_UNKNOWN`: an email with no clear answer

Look for the message in the Resend dashboard, then decide as above.

## Workers

- **Stop one safely:** send `SIGTERM`. It takes no new tasks and gets 10 s to finish the running ones.
- **It was killed:** its tasks that are safe to repeat and have attempts left move after the lease expires (30 s by default). The others end as
  `OUTCOME_UNKNOWN` or `TIMED_OUT` and wait for you under **Operations**. The worker
  leaves `orchestrix_workers_alive` after 15 s. **Operations** then shows it as `not responding` until a
  living worker removes the row, one hour after its last sign of life. A worker that was stopped safely
  disappears at once.
- **API without a worker:** `ORCHESTRIX_WORKER_ENABLED=false`. At least one node must keep it on, or
  nothing runs, no schedule fires and nothing is cleaned up. With Kafka on, such a node still sends
  events but does not read them.

## Kafka

The broker in `docker-compose.yml` has no authentication. It is published on `127.0.0.1` only, so it is reachable only from the same computer.

Kafka is a second way to start a task. PostgreSQL holds the task queue, so tasks can still execute without Kafka. Unsent outbox events remain subject to the documented retention policy. Do not switch it on for
speed: four-step runs were not faster with it in the local measurements (ADR-013).

### The broker cannot be reached

Runs go on through the poller, and events wait in the outbox. But the publisher holds one database connection for up to 60 s per
try, again and again ([known defect](known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection)). The log says `Kafka send failed for outbox event`. If the
broker will be away for long, restart the nodes with `ORCHESTRIX_KAFKA_ENABLED=false`. With Kafka off, unsent events are deleted after
14 days ([data-retention.md](data-retention.md)); before that, they are sent when Kafka is on again.

### An outbox event was set aside

```sql
SELECT id, event_type, attempts, failed_at, last_error FROM outbox_events WHERE failed_at IS NOT NULL;
```

Fix the cause (for example the broker's `message.max.bytes`), then put it back in line:

```sql
UPDATE outbox_events SET failed_at = NULL, last_error = NULL WHERE id = <id>;
```

It is now sent after newer events of the same run, so a consumer that needs strict order must check for that.

### Events in the dead-letter topic

```bash
docker exec orchestrix-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
  --topic orchestrix.events.dlt --from-beginning --property print.headers=true --timeout-ms 5000
```

The headers contain the original position and the error. The task itself has already been picked up by the
poller, so there is usually nothing to replay. To replay anyway, after fixing the consumer, publish the
stored event again; the inbox ignores it if it was already handled:

```sql
UPDATE outbox_events SET published_at = NULL WHERE id = <eventId from the message>;
```

## Database

- **Backup:** `pg_dump -Fc -d orchestrix -f orchestrix.dump`. **Restore** into an empty database with
  `pg_restore -d orchestrix orchestrix.dump`, then run `DELETE FROM user_sessions;`, because the backup also brings back sessions
  that ended since then. Everybody signs in again. All state is in PostgreSQL. Tested on 30 December 2026 while runs were active: 473 MB were back
  after 22 s and every table was equal to the backup ([report](reliability-report.md#backup-and-restore)). There is no automatic backup.
- **It was down:** waiting tasks continue when it is back, but look at **Operations** for failed runs. A tool can finish its work outside while its result
  cannot be saved. If the database is back within about 30 s, the result may still be saved, unless the lease expires meanwhile and recovery is faster. If it is lost:
  - a task that is safe to repeat runs again, if it has attempts left;
  - a task that is not safe to repeat fails with [`OUTCOME_UNKNOWN`](#outcome_unknown-nobody-knows-whether-a-step-that-must-not-run-twice-has-happened), and a person has to check;
  - a task on its last attempt ends as `TIMED_OUT`, and its run needs a retry.
- **`password authentication failed`:** the password of the backend is not the one in the database. For the local Compose database see [below](#a-database-volume-with-the-old-password).
  `no password was provided` means that `ORCHESTRIX_DB_PASSWORD` is not set in the shell of the backend.
- **Migrations** run at startup. A failed one stops the app and leaves the old schema.
- **Old data** is deleted automatically: [data-retention.md](data-retention.md).

### A database volume with the old password

Docker sets the password only when it creates the volume. A volume from before 29 December 2026 has the old public password `orchestrix`. First set
`ORCHESTRIX_DB_PASSWORD` in `.env`, then choose one:

- **Keep the data:** change the password inside the database. No old password is needed, because the connection is made inside the container.

  ```bash
  docker compose up -d db
  docker compose exec db psql -U orchestrix -d orchestrix
  ```

  Type `\password`, enter the value from `.env` twice (nothing is shown while you type), then `\q`.
- **Delete the data:** `docker compose down -v` deletes the local database for good. `docker compose up -d db` then creates an empty one with the new password.

## Going back to an older version

The older version keeps working with a newer schema, but Flyway may refuse to start it. If the demo accounts are configured
(`db/seed`, always so in the `demo` profile), their migrations have high numbers (V100, V101). A newer schema migration such as
V12 then looks like a missing file: `Detected applied migration not resolved locally: 12`. Start the older version with

```
SPRING_FLYWAY_IGNOREMIGRATIONPATTERNS=*:future,*:missing
```

and remove the setting when you update again. Do not edit `flyway_schema_history`. With the default settings (schema only) this is
not needed. Before ADR-048 the application did not reserve AI calls, so an older version can go over the daily AI budget again.
A version from before ADR-052 and ADR-053 (schema V12 or lower) accepts tokens whose session has ended, and checks only the old approval rule. Tokens it issues
have no session, so the newer version asks for a new sign-in. During an update of several nodes a user may have to sign in more than once.

## Someone must lose access now

- **One workspace:** remove them on the **Members** page. Their next request and their queued tasks are refused at once. Where
  member changes are switched off, delete the row from `workspace_members`.
- **The whole account:** `UPDATE users SET status = 'DISABLED' WHERE email = '...';` This also ends every session, and enabling the account
  again does not bring them back.
- **Somebody else may have their token:** `DELETE FROM user_sessions WHERE user_id = <id>;` They have to sign in again.
- **Somebody else knows their password:** there is no page for it. Write a new BCrypt hash into `users.password_hash`. That also ends every session.
- **Everyone:** `DELETE FROM user_sessions;`. If the signing key itself may be known, change
  `ORCHESTRIX_JWT_SECRET` and restart.
