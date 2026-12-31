# How long data is kept

`RetentionJob` runs on every node that has the worker switched on: 5 minutes after it starts, then every hour.

| Data | Kept for | Setting |
|---|---|---|
| Finished runs with their tasks, approvals, timeline and email records | 90 days after they end | `ORCHESTRIX_RETENTION_RUNS` |
| Outbox events | 14 days, but with Kafka on only after they were sent | `ORCHESTRIX_RETENTION_EVENTS` |
| Inbox entries (which events were handled) | 14 days | `ORCHESTRIX_RETENTION_EVENTS` |
| Sign-in sessions | Until they expire (8 h) or end; expired ones are removed every hour | `ORCHESTRIX_TOKEN_TTL_MINUTES` |
| Kafka messages | The broker's setting, 7 days by default | Broker |
| Runs that have not ended | Until they end (72 h limit) | |
| Workflows, versions, schedules, AI proposals, AI call log, accounts, member changes | Not deleted | |

- **Deleting is final.** To keep runs longer, set for example `ORCHESTRIX_RETENTION_RUNS=3650d` before the first start.
- Events must be kept at least 7 days, and the app refuses to start with less. The inbox recognises repeated
  Kafka messages, so it has to remember them for as long as Kafka can deliver them.
- After a run is deleted, its `Idempotency-Key` can start a new run.
- It deletes 100 runs or 5,000 events per transaction, so it never holds locks for long.
- There is no export, and no way yet to delete one person's account and data.
