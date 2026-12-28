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
| `orchestrix_lease_recovered_total` | Rarely moves. Steady growth means workers are dying |
| `orchestrix_outbox_backlog` (Kafka on) | Close to 0. With Kafka off it only counts unsent events, which is normal |
| `orchestrix_outbox_set_aside_total`, `orchestrix_events_dead_lettered_total` | 0 |
| `orchestrix_events_consumer_lag` (Kafka on) | Close to 0. `NaN` means Kafka could not be asked |

## Follow one run through the logs

Every line written while a task runs carries the run, task and attempt:
`[run=42 task=notify attempt=1]`. Search for `run=42`. In the `demo` profile the log is JSON, with the
field `executionId`. With a collector (`docker compose --profile observability up -d` and
`MANAGEMENT_OTLP_TRACING_ENDPOINT=http://localhost:4318/v1/traces`), Jaeger on port 16686 shows the request
and its tasks as one trace; search for the tag `orchestrix.execution_id=42`. The timeline on the run page shows the same story from the database.

## A run failed

1. Open **Operations**, then the run. The red text names the task and the reason.
2. Open **History** under Attempts to see every try, its worker and its error.
3. Look up the code in [failure-modes.md](failure-modes.md).
4. Press **Retry failed tasks** when the cause is gone. Finished tasks are kept. Approvals are asked again.

### `OUTCOME_UNKNOWN`: a worker died during a step that must not run twice

The step may or may not have happened. Check the outside system first. If it did **not** happen, retry the
run. If it did, do not retry; start the remaining work as a new run.

### `DELIVERY_UNKNOWN`: an email with no clear answer

Look for the message in the Resend dashboard, then decide as above.

## Workers

- **Stop one safely:** send `SIGTERM`. It takes no new tasks and gets 10 s to finish the running ones.
- **It was killed:** nothing to do. Its tasks move after the lease expires (30 s by default), and it
  leaves `orchestrix_workers_alive` after 15 s. **Operations** then shows it as `not responding` until a
  living worker removes the row, one hour after its last sign of life. A worker that was stopped safely
  disappears at once.
- **API without a worker:** `ORCHESTRIX_WORKER_ENABLED=false`. At least one node must keep it on, or
  nothing runs, no schedule fires and nothing is cleaned up. With Kafka on, such a node still sends
  events but does not read them.

## Kafka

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
  `pg_restore -d orchestrix orchestrix.dump`. All state is in PostgreSQL. Rehearsed on
  23 December 2026: every table was identical after the restore, and the app started on the copy.
- **It was down:** nothing to do after it is back. Running tasks finish or are recovered.
- **Migrations** run at startup. A failed one stops the app and leaves the old schema.
- **Old data** is deleted automatically: [data-retention.md](data-retention.md).

## Someone must lose access now

Remove them on the **Members** page. Their next request and their queued tasks are refused at once. Where
member changes are switched off, delete the row from `workspace_members`. To sign everyone out, change
`ORCHESTRIX_JWT_SECRET` and restart.
