# Architecture decisions

Each entry: context, decision, alternatives, consequences.

## ADR-001 Modular monolith with an in-process worker
- **Context:** One developer, 8 GB laptop, spec asks for clear architecture, not microservices.
- **Decision:** One Spring Boot app with packages `identity`, `workflow`, `execution`, `tool`, `ai`, `audit`. The worker (`TaskWorker` + `WorkerScheduler`) runs in the same JVM on a timer and can be switched off with `ORCHESTRIX_WORKER_ENABLED=false`, so API-only and worker-only nodes are possible from the same jar.
- **Alternatives:** Separate worker service; microservices per module.
- **Consequences:** Simple to run and debug. Module boundaries are package-level only (no enforced compile-time boundaries yet).

## ADR-002 PostgreSQL is the source of truth and the queue (Kafka added later as optional, see ADR-013)
- **Context:** Spec allows "complete PostgreSQL-backed worker execution first and add Kafka after the durable engine works". Kafka + ZooKeeper/KRaft costs about 1 GB RAM locally.
- **Decision:** Workers poll `task_executions` and claim with `FOR UPDATE SKIP LOCKED`. Every state change also writes an `outbox_events` row in the same transaction; no publisher reads it yet.
- **Alternatives:** Kafka now; Redis queue.
- **Consequences:** Exactly one moving part to keep consistent. Polling adds up to `poll-interval-ms` (500 ms) latency. The outbox is ready for a Kafka publisher (Phase 2) without changing the engine. `inbox_events` is not created until there is a consumer that needs it.
- **Update (28 December 2026):** Partly replaced. ADR-013 added the publisher, the consumer and `inbox_events`. Since ADR-019 a finished task triggers the next claim at once, so the poll interval mostly delays the first task of a run. With Kafka off, still nothing reads the outbox. "Every state change" above was too strong: some changes share one record or have only an audit row ([what is recorded](docs/architecture.md#what-is-recorded)).

## ADR-003 Atomic claims: conditional UPDATE + SKIP LOCKED, plus a lease
- **Context:** A task must never run on two workers at once, and a crashed worker must not hold a task forever.
- **Decision:** `TaskClaimer` runs one statement: a CTE selects the oldest READY (or due RETRY_WAIT) task of a RUNNING execution `FOR UPDATE OF c SKIP LOCKED`, and the UPDATE sets RUNNING, `lease_owner`, `lease_expires_at = now() + lease`, increments `attempt_count` and `version`. `LeaseRecoveryJob` reschedules RUNNING tasks whose lease passed.
- **Alternatives:** Optimistic-only claims (`UPDATE … WHERE status='READY' AND version=?`) which cause many failed races under load; advisory locks.
- **Consequences:** Concurrent workers take different rows without blocking each other (tested with 6 threads × 20 tasks). Delivery is at-least-once: if a worker is slower than its lease, the task can run again; tools declare `idempotent` and receive an idempotency key (`executionId:taskKey`).

## ADR-004 Fencing with (workerId, attempt) and a per-execution row lock
- **Context:** Two problems: (1) a slow worker reporting after its lease was recovered; (2) two workers finishing two prerequisites at the same moment, each not seeing the other's commit, so the dependent task is never unblocked.
- **Decision:** (1) `completeTask` only accepts a result if the task is still RUNNING with the same `lease_owner` and `attempt_count`; otherwise it records `STALE_RESULT_DISCARDED`. (2) Every engine operation that changes an execution's tasks first locks the `workflow_executions` row (`FOR NO KEY UPDATE`, see the update). `TaskExecution` has an `@Version` column so a claim racing a cancel becomes an optimistic-lock failure that `ConcurrencyRetry` re-runs.
- **Alternatives:** SERIALIZABLE isolation for everything (more aborts, harder to reason about).
- **Consequences:** Per-execution changes are serialized; different executions still run in parallel.
- **Update (28 December 2026):** This entry used to say `SELECT … FOR UPDATE`. On PostgreSQL, Hibernate 6.6.53 sends `FOR NO KEY UPDATE` for this lock. The code did not change, and two such locks still exclude each other. The weaker lock also lets a claim, which already holds a task row, insert an audit row that refers to the run; with `FOR UPDATE` a claim and a cancel could deadlock ([locks](docs/architecture.md#two-kinds-of-row-lock)). The claim itself is native SQL and does use `FOR UPDATE … SKIP LOCKED` (ADR-003).
- **Update (29 December 2026, before the correction):** This entry recorded the defect as it was in release `v0.1.0` (`87437c7`). Re-running is limited to three tries without a wait. While many short tasks were being claimed, all three could fail, and the cancel was refused with 409. When this was written, it was a known defect that was not fixed ([details](docs/known-limitations.md#fixed-after-v010-cancelling-could-fail-while-many-short-tasks-were-being-claimed)).
- **Update (later on 29 December 2026, the correction):** [ADR-045](#adr-045-stopping-a-run-locks-its-waiting-tasks) replaces the part of this decision that left a claim racing a cancel to `@Version` and `ConcurrencyRetry`. Whatever stops a run now locks its waiting tasks first. The rest of this entry still applies: the fencing, the run lock, and `@Version` with its re-runs for the races that remain. Release `v0.1.0` does not contain the correction.

## ADR-005 State machines in the domain, not in controllers
- **Decision:** `TaskStatus` / `ExecutionStatus` hold the allowed-transition tables; entity methods (`markReady`, `succeed`, `scheduleRetry`…) refuse illegal moves. Only `ExecutionEngine` calls them. Database CHECK constraints back the most important invariants (`attempt_count <= max_attempts`, RUNNING ⇒ lease present, no self-dependency, one PUBLISHED version per workflow, one PENDING approval per task).
- **Consequences:** Illegal transitions fail loudly in tests; even a bug in service code cannot exceed the retry ceiling.
- **Update (28 December 2026):** One transition does not go through these methods. The claim (ADR-003) sets RUNNING directly in SQL, and the conditions in that statement decide which tasks qualify ([states](docs/architecture.md#states)).

## ADR-006 Immutable workflow versions
- **Decision:** `definition_json` is insert-only (`updatable = false`). Editing creates version n+1. Executions store `workflow_version_id`. Publishing archives the previously published version.
- **Consequences:** A running execution is never affected by later edits (tested).

## ADR-007 Cooperative cancellation
- **Decision:** Cancel marks the execution CANCELLED and cancels every task that has not started. A RUNNING task is not interrupted: its real outcome is recorded when it finishes, but nothing new is scheduled.
- **Alternatives:** Interrupting threads (unsafe for external side effects that may already be in flight).
- **Consequences:** The record reflects what actually happened. Long-running tools would need a cancellation check (none exist yet).

## ADR-008 Retry policy
- **Decision:** Errors are retryable (timeouts, provider unavailable, unexpected handler errors) or permanent (bad input, authorization, approval rejected, output too large). Retryable errors wait `half + random(half)` of `min(max, base·2^(n-1))` (equal jitter). A timed-out non-idempotent tool is **not** retried (ambiguous outcome). Operator retry resets only FAILED/TIMED_OUT/CANCELLED tasks; SUCCEEDED tasks are never re-run.

## ADR-009 JWT with Spring's resource server; roles stay in the database
- **Decision:** `spring-boot-starter-oauth2-resource-server` validates HS256 tokens (Nimbus), `JwtEncoder` issues them at login. The token carries only the user id; workspace roles are read from `workspace_members` on every request via `@CurrentWorkspace`.
- **Alternatives:** Sessions + cookies (needs CSRF handling); roles in the token (stale after a role change); a third-party JWT library.
- **Consequences:** Removing a member takes effect immediately, including for tasks already queued (the worker re-checks the requester's role before running each task). Tokens cannot be revoked before expiry (8 h default).
- **Update (31 December 2026):** The last sentence is no longer true. Since ADR-052 every token belongs to a session in the database, and ending the session ends the token.

## ADR-010 AI is proposal-only, behind a provider-neutral gateway
- **Decision:** `AiGateway` interface; `FakeAiGateway` is the only adapter (deterministic, keyword-based, with triggers that simulate timeouts, malformed JSON, unknown tools and cycles). Output is parsed strictly (unknown fields rejected) and validated by the same `WorkflowValidator` with the caller's role. Valid → `PENDING_REVIEW`; accepting creates a DRAFT workflow that still needs publish + run. Every call is logged in `ai_requests`.
- **Alternatives:** Spring AI with a real provider now.
- **Consequences:** CI needs no API key. Real-provider adapter, rate limits and cost tracking are Phase 2.
- **Update (28 December 2026):** The fake is no longer the only adapter. ADR-014 added the Anthropic adapter, the rate limit and cost tracking. The fake stays the default, and AI is still proposal-only.

## ADR-011 Tool allowlist compiled into the app
- **Decision:** Tools are Spring beans implementing `ToolHandler`; `ToolRegistry` is the allowlist. `http.mock` takes an endpoint *name*, never a URL. No shell, code or SQL tool exists. The spec's `tool_definitions` table is not created: definitions live in code, so there is nothing to tamper with at runtime.
- **Consequences:** Adding a tool is a code change and a deploy, which is intended for this MVP.

## ADR-012 Testcontainers for integration tests
- **Context:** MVP integration tests needed a hand-started PostgreSQL and an opt-in `ORCHESTRIX_IT_DB` switch, so `mvn verify` silently ran unit tests only on most machines.
- **Decision:** One shared `PostgreSQLContainer("postgres:16-alpine")` per JVM with `@ServiceConnection`; tables are truncated between tests. `@Testcontainers(disabledWithoutDocker = true)` skips (not fails) when Docker is missing. Failsafe runs `*IT` in `verify`.
- **Alternatives:** H2 (would not test `SKIP LOCKED`, partial indexes or CHECK constraints); keep the opt-in switch.
- **Consequences:** Same PostgreSQL version as production in every run, CI no longer needs a service container. Tests need Docker; first run pulls images.

## ADR-013 Kafka as an optional delivery path: outbox publisher + inbox
- **Context:** Phase 2 asks for the outbox to be published to Kafka and consumed idempotently, without making the 8 GB laptop run a broker for every demo.
- **Decision:** `OutboxPublisher` polls unpublished `outbox_events` with `FOR UPDATE SKIP LOCKED`, sends each with key = execution id (per-execution order on one partition), waits for the ack (`acks=all`, idempotent producer) and then sets `published_at`. On failure it bumps `attempts` and stops the batch. `TaskEventConsumer` reacts to "task READY" events and claims that exact task; the `inbox_events (consumer_name, event_id)` insert and the claim share one transaction, so a redelivery is a no-op and a failed claim leaves no inbox row. Everything is behind `ORCHESTRIX_KAFKA_ENABLED` (default false); the PostgreSQL poller stays on as a fallback.
- **Alternatives:** Debezium CDC (another service to run); Kafka transactions (exactly-once only inside Kafka, the side effects are in PostgreSQL anyway); dropping the poller (a lost event would strand a task).
- **Consequences:** At-least-once publish, effectively-once processing per consumer. Correctness never depends on Kafka. The claim SQL is the same statement for both paths, so the fencing and lease rules are unchanged.
- **Update (28 December 2026):** This entry used to say that Kafka lowers latency compared with the 500 ms poll. Measurements do not support that as a general claim. Median (95th percentile) run time in ms, 30 runs each, one local machine:

  | Setup | 1 step | 4 steps in a row |
  |---|---|---|
  | No Kafka, 500 ms poll (default) | 317 (476) | 348 (432) |
  | No Kafka, 200 ms poll | 148 (217) | 162 (279) |
  | Kafka, 500 ms poll | 120 (237) | 364 (783) |
  | Kafka, 5,000 ms poll | 141 (222) | 769 (858) |

  One-step runs got faster, four-step runs did not. `WorkerPool` looks for the next task as soon as one finishes; a task started by Kafka does not trigger that, so the next step waits for the next publish or poll. A shorter poll helped both cases without a broker. Also changed since: one node publishes at a time (ADR-034, instead of `SKIP LOCKED`), and an unreachable broker holds a database connection ([known defect M-8](docs/known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection)).

## ADR-014 Real AI provider: official Anthropic Java SDK behind AiGateway (not Spring AI)
- **Context:** Phase 2 asks for one real provider adapter "via Spring AI" with timeouts, rate limits and token/cost/latency tracking, tested with the fake. Spring AI 2.x moved its Anthropic module onto the official Anthropic Java SDK but needs Spring Boot 4; Spring AI 1.1.x (Boot 3.5) still uses its own HTTP client, which lags new model parameters (for example effort and server-side fallbacks on current Claude models).
- **Decision:** `AnthropicAiGateway` uses the official SDK (`com.anthropic:anthropic-java`) directly, behind the existing provider-neutral `AiGateway`. Selected by `ORCHESTRIX_AI_PROVIDER=anthropic`; the fake stays the default. Model `claude-opus-5-5`, effort `low`, `max_tokens` 4096, server-side fallbacks on (the model that actually answered is stored). The key is read from the environment by the SDK, never from config. Errors are mapped to TIMEOUT / RATE_LIMITED / REFUSED / NOT_CONFIGURED / PROVIDER_ERROR without copying provider messages. A per-workspace sliding-window limit (default 10 calls/min) returns 429 before any provider call. Cost = tokens x configured list price.
- **Alternatives:** Spring AI 1.1 (extra abstraction layer, older client); upgrade to Boot 4 for Spring AI 2 (large unrelated migration); Resilience4j rate limiter (comes with the resilience step).
- **Consequences:** One dependency, no Boot upgrade, and current API features are available. Moving to Spring AI later only means writing another `AiGateway` adapter. Tests run the real SDK against a local mock HTTP server, so CI needs no key and spends nothing.

## ADR-015 Observability: Micrometer + Prometheus, OTel tracing hooks, a circuit breaker on AI calls
- **Context:** Phase 2 asks for Resilience4j, OpenTelemetry, Micrometer/Actuator metrics and dashboards, while the laptop has 8 GB.
- **Decision:** Application metrics via Micrometer (`orchestrix.*`, low-cardinality tags only: tool, outcome, provider, never ids or user text), exported at `/actuator/prometheus`. Tracing through Micrometer's OpenTelemetry bridge: trace ids in logs always, OTLP export only when an endpoint is configured. A Resilience4j count-based circuit breaker around the AI provider (window 10, opens at 50% failures after 5 calls, 30 s open, 2 trial calls); only timeouts, provider errors and provider rate limits count as failures, not refusals or bad output. Prometheus and Grafana (provisioned dashboard) live in an optional compose profile.
- **Alternatives:** Spring Boot's Resilience4j starter with annotations (less explicit about which outcomes count as failures); a breaker around every tool (tools are mocks today); always-on Grafana/Prometheus (memory).
- **Consequences:** Operators can see queue depth, failures by category, expired leases and AI spend at a glance, and an AI outage fails fast with `CIRCUIT_OPEN` instead of holding requests for 30 s. Breaker state is per node.

## ADR-016 RAG / pgvector: not added
- **Context:** The spec lists RAG with pgvector as optional, "only if core execution is stable and workspace-level retrieval permissions can be enforced". The user asked to add it only if needed.
- **Decision:** Not added. Nothing in OrchestriX needs retrieval today: the model only needs the tool catalog, which is small, versioned with the code, and already sent in full in the prompt. A retrieval layer would also need an embeddings provider (Anthropic has no embeddings API, so a second paid vendor or a local model), the pgvector extension, and a corpus that does not exist yet.
- **Alternatives:** pgvector over past accepted workflows as few-shot examples, filtered by workspace_id (the most useful future option); a local embedding model.
- **Consequences:** No new paid service or extension. If a corpus appears (for example many accepted workflows per workspace), revisit with workspace-filtered retrieval and an evaluation set that shows it improves proposal validity.

## ADR-017 Overall run timeout and approval expiry
- **Context:** `TIMED_OUT` existed for whole runs but nothing set it, and an approval nobody answered kept its run open forever.
- **Decision:** Each run stores `deadline_at` (default 72 h) and each approval `expires_at` (default 24 h), set from `orchestrix.limits.*` when the row is created. `DeadlineJob` finds rows past their limit and the engine applies the change under the execution lock. A run past its deadline becomes TIMED_OUT. An expired approval fails its task and its run, like a rejection, because running a gated task without a decision would defeat the gate. The run limit is wall-clock time and includes approval waits. Both outcomes can be retried by an operator, with a fresh deadline and a new approval.
- **Alternatives:** Pausing the run clock during approvals (more state, and no upper bound on a run); computing limits at query time from `created_at` (changing the setting would change runs already in progress); per-workflow limits in the spec (possible later, needs a schema change).
- **Consequences:** Every open run ends. `spring.flyway.out-of-order` is now on: the demo seed is V100, so a database created earlier refused V6 at startup. The alternative, numbering schema migrations above 100, would mix them with the seed.

## ADR-018 Public demo: one image on Render, database on Neon
- **Context:** The project needs a link to show in interviews, at no cost.
- **Decision:** One Docker image in which Spring Boot also serves the built React UI, run by Render's free web service and configured by `render.yaml`. PostgreSQL is on Neon's free plan. A `demo` profile loads sample workflows, forces the fake AI provider, requires a signing key, hides metrics and raises the login limits (the passwords are public, so a lockout would only let one visitor block the others). The image contains a class data sharing archive made at build time to shorten cold starts.
- **Alternatives:** Render's free PostgreSQL (deleted after 30 days); a separate static site for the UI (needs CORS or a proxy, and a second thing to deploy); a paid always-on instance.
- **Consequences:** Free, but the first visit after 15 idle minutes waits for a cold start, and all visitors share one data set.

## ADR-019 Parallel worker slots and lease renewal
- **Context:** A node ran one task at a time, and a tool running longer than the lease would have been taken over while still working.
- **Decision:** `WorkerPool` gives each node N slots (default 4, 2 in the demo) on virtual threads and claims a task only when a slot is free. Each slot is a separate lease owner. While a tool runs, the thread waiting for it renews the lease every third of its duration, with the same fencing condition as a completion. A failed renewal because of a database error is retried at the next step; a lost lease interrupts the tool. Shutdown stops claiming and waits up to 10 s for running tasks.
- **Alternatives:** Claiming batches into an in-memory queue (leases run down while tasks wait); one lease owner per process (an operator retry resets the attempt count, so a stuck slot's late result could match a newer claim by the same process); a separate heartbeat thread (more shared state, and it could outlive the task it protects); longer leases (slower crash recovery).
- **Consequences:** Independent tasks of a run really overlap, and dependents start as soon as a task finishes. The limit should stay below the connection pool size, because claims and completions each need a connection.

## ADR-020 Cron schedules on PostgreSQL
- **Context:** Runs could only be started by hand or through the API.
- **Decision:** `workflow_schedules` stores a five-field cron expression, a time zone and `next_fire_at`. `ScheduleJob` claims due rows with `SKIP LOCKED`; starting the run and advancing `next_fire_at` are one transaction, and a unique `(schedule_id, scheduled_for)` index backs it up. Runs use the published version at that moment and the creator's current role. After downtime the overdue time fires once, and missed ticks are not replayed. A schedule that cannot start its run stores the reason and tries again at its next fire time.
- **Alternatives:** Quartz (its own tables and locking for something three queries do here); Spring `@Scheduled` per workflow (in memory, and every node would fire); replaying every missed tick (a flood of runs after an outage).
- **Consequences:** No new dependency; parsing and daylight saving come from Spring's `CronExpression`. The finest schedule is once a minute, and runs of one schedule may overlap.

## ADR-021 Real email step: a delivery ledger plus the provider's idempotency key
- **Context:** Every tool so far was a mock. A real send cannot be undone, and the engine runs tasks at least once, so a crash, a timeout or an operator retry could send the same message twice.
- **Decision:** `email.send` calls Resend. Before the call, `email_deliveries` gets one row per task with a random key, which is sent as Resend's `Idempotency-Key`. A task whose row is SENT returns the stored result without calling the provider. An unclear try (timeout, crash, 5xx) stays IN_FLIGHT and is repeated with the same key, which Resend deduplicates for 24 hours. After 23 hours the step refuses with `DELIVERY_UNKNOWN` instead of risking a second email. A clear refusal (4xx) with no earlier unclear try becomes NOT_SENT and may be retried at any time with a new key. The step always needs approval, can only write to addresses in the server's settings, is off by default, and is never created in the `demo` profile.
- **Alternatives:** Slack incoming webhooks (no documented way to deduplicate, so a lost answer forces a choice between losing and repeating the message); SMTP (same problem); using `executionId:taskKey` as the provider key (a recreated database would reuse keys the provider still remembers, and the new email would silently not be sent); a ledger alone (cannot tell whether a crashed send went out).
- **Consequences:** One task sends at most one email, relying on Resend's documented 24-hour deduplication. In the rare case of an unclear send that is not resolved in 23 hours, a person has to check. Two separate runs are two emails. Every worker node needs the same email settings.

## ADR-022 One scheduler thread per background job
- **Context:** The crash demo (docs/crash-demo.md) showed a lost task being picked up 27 s after its worker was killed, with an 8 s lease. Polling, lease recovery, deadlines and the outbox publisher shared Spring's single default scheduler thread, so a worker draining the queue did no recovery meanwhile.
- **Decision:** `spring.task.scheduling.pool.size: 5`, one thread for each `@Scheduled` job (the cron schedule job from ADR-020 is the fifth). Each job still never overlaps itself (`fixedDelay`).
- **Alternatives:** Recover leases inside the poll loop (mixes two jobs, and one slow task still delays it); a separate recovery node (one more process to run).
- **Consequences:** The takeover took 8 to 11 s in four demo runs. A worker now needs a few database connections at once; the smallest configured pool is 4.
- **Update (28 December 2026):** The pool size is now 8, because three more jobs were added: retention, worker heartbeat and Kafka lag. The rule is still one thread per job.

## ADR-023 Claim query: ordered partial index and a scalar subquery
- **Context:** With a long queue, claiming one task could take up to 178 ms (docs/load-test.md). The query joined tasks to runs, and the only index on waiting tasks was ordered by status, so PostgreSQL could compare every waiting task with every running run and sort the matches to return one row. It did this when its table statistics were out of date, which is normal right after a burst.
- **Decision:** V9 replaces the index with a partial index on `task_executions (id)` for READY and RETRY_WAIT. The run's status and deadline are checked with a scalar subquery, which PostgreSQL does not turn into a join, and the UPDATE looks its row up by id. The claim transaction also sets `enable_sort` and `enable_bitmapscan` off with `SET LOCAL`, so PostgreSQL reads the queue in order even when its statistics are old. The locking, order and conditions are unchanged.
- **Alternatives:** Index and subquery without the settings (tested: right after a burst it still read and sorted the whole queue, about 1.8 ms per claim); the new index next to the old one, with the join kept (the planner did not use it); `ANALYZE` on a timer (treats the symptom, and a burst can still arrive in between); copying the run's status onto each task (one more thing to keep in step); claiming in batches (leases run down while tasks wait).
- **Consequences:** A claim took 0.11 ms in every test with 2,000 runs queued. Each claim makes one more round trip to the database. The settings also apply to the few lookups by id in the same transaction, which use neither sorts nor bitmap scans. Waiting tasks whose run is past its deadline are skipped one by one, and `DeadlineJob` removes them within seconds.

## ADR-024 The person who started a run cannot approve it
- **Context:** Any member could approve a waiting task, including the person who started the run, so one person could start a run and approve it alone.
- **Decision:** `ExecutionEngine.decideApproval` compares the approver with the run's requester under the execution lock and answers 403 when they match, whatever their role. Rejecting your own run is allowed, because it only stops work. For a scheduled run the requester is the schedule's creator.
- **Alternatives:** Let admins approve their own runs (the exception would become the normal path); a separate APPROVER role (still allows one person to do both); hiding the button only (the API would stay open).
- **Consequences:** A workspace with one member cannot finish a run that needs approval. The live demo offers a switch to the second public account. Someone with two accounts can still approve for themselves; the check is per account.
- **Update (28 December 2026):** The owner reviewed the rule and kept it as a **limited separation-of-duties control**. Two paths stay open: a workflow's author can approve a run that someone else started, and an admin or operator who edits another person's schedule can approve the resulting run. A person may therefore approve content they wrote or changed. Refusing authors and editors too was not chosen: it could leave a small team without anyone who may approve, and it needs its own implementation and tests. Details: [known limitations](docs/known-limitations.md#the-approval-rule-is-a-limited-control).
- **Update (30 December 2026):** The two paths are closed, see ADR-053.

## ADR-025 A task that is unsafe to repeat is not run again when its outcome is unknown
- **Context:** Tools declare whether they are idempotent, and a timeout already respected that. Lease recovery and unexpected tool crashes did not, so a non-idempotent tool could act twice after a worker died.
- **Decision:** When a lease expires, or a tool crashes or is interrupted, a non-idempotent task fails (`OUTCOME_UNKNOWN`, `HANDLER_ERROR`, `INTERRUPTED`) and so does its run. An operator checks and may retry.
- **Alternatives:** Always repeat (duplicates a real effect); never repeat anything (every crash would need a person); a delivery ledger per tool, as `email.send` has (best, but it needs a provider that can recognise repeats).
- **Consequences:** The engine is at least once for idempotent tools. Others are not repeated after a crash, a timeout or a lost lease, and a person settles unclear cases.
- **Update (28 December 2026):** This entry used to say that others start at most once per operator decision. That is too strong: a tool that throws a `ToolException` marked retryable is retried even if it is not idempotent. No current tool does this, because `notify.mock`, the only non-idempotent one, reports only permanent errors. A future one must not mark an error as retryable once it may have acted.

## ADR-026 Limits per workspace, tool and AI budget
- **Context:** Only sign-in and AI calls were limited. One workspace could fill the database or call a real provider without end.
- **Decision:** Sliding one-minute windows in memory for workflow changes, run starts and calls per tool, and a daily AI budget per workspace, summed from `ai_requests`. API limits answer 429 with `Retry-After`. A task over its tool's limit goes back to RETRY_WAIT until the window has room. A tool result must contain `result` and only outputs the tool declared.
- **Alternatives:** Redis (another service to run); limits at a gateway (does not see tool calls).
- **Consequences:** Limits are per node and reset on restart. A rate-limited try uses an attempt, so a very busy tool can use them all up. The AI budget is checked before a call and nothing is reserved, so concurrent calls can go far over it.
- **Update (29 December 2026):** The sentence about the AI budget was corrected, because it had understated the problem. In a test with a fake provider, the estimated cost of parallel calls reached about four times the budget ([limits](docs/known-limitations.md#simplifications-in-the-mvp)). The code did not change.
- **Update (29 December 2026):** Calls are now reserved before they start (ADR-048).

## ADR-027 Events: a version, a dead-letter topic, and setting aside what can never be sent
- **Context:** One event that Kafka refused blocked all later ones, a bad message blocked its partition while it was retried, and consumers could not tell event formats apart.
- **Decision:** Events carry `schemaVersion`. The consumer sends unreadable events to `<topic>.dlt` at once and others after three retries. The publisher sets `failed_at` on events with errors about the message itself (too large, not serialisable) and goes on; every other error still stops the batch.
- **Alternatives:** A schema registry (one topic with one producer does not need it); setting an event aside after N failures of any kind (a long broker outage would set everything aside).
- **Consequences:** Order within a run can break around an event that was set aside. Both cases have a metric and a runbook entry.

## ADR-028 Finished runs are deleted after 90 days
- **Context:** Nothing was ever deleted, so tables and personal data in run inputs would grow forever.
- **Decision:** `RetentionJob` deletes finished runs after 90 days and events after 14, in small `SKIP LOCKED` batches. Both are settings. Events must be kept at least 7 days, because the inbox has to outlive Kafka's own retention.
- **Alternatives:** Monthly partitions (faster for much larger tables, but foreign keys and unique indexes get harder); archiving to files (nothing reads them today).
- **Consequences:** The timeline of a deleted run is gone. An installation that needs a longer audit trail must raise the setting.

## ADR-029 Sign-up and member management
- **Context:** Accounts and memberships came only from the seed migration.
- **Decision:** People can register (their own workspace is created with it), create workspaces, and admins can add existing accounts, change roles and remove members. Member changes lock the workspace row and check the caller's role again, so two admins cannot remove each other at the same moment. Every change is audited. `ORCHESTRIX_SELF_SERVICE=false` turns all of it off, as in the demo.
- **Alternatives:** Invitation links by email (needs a verified sending domain); an external identity provider (more to run and explain than this project needs).
- **Consequences:** Email addresses are not verified, and registering or adding a member reveals whether an address has an account. An installation open to the internet should switch self-service off or put an identity provider in front.

## ADR-030 Tools declare their output types, audited fields and credentials
- **Context:** Output was checked by name only, every task was audited the same way, and any tool could read the email key from the server's settings.
- **Decision:** `ToolDefinition` declares a type for each output, the inputs and outputs to audit, and the credentials the tool needs. The worker refuses a result of the wrong type, and puts only the tool's own credentials into its `ToolContext`. `ToolCredentials` stops the server at startup if a credential is missing or was not declared. Audited fields are written to the audit row, not to the Kafka event.
- **Alternatives:** Auditing all inputs (copies private texts into a second place); a secrets manager (another service, and it does not decide which tool may read what); one process per tool (real isolation, but far more to run).
- **Consequences:** A new tool has to state what it needs. Tools run in the same process, so this limits mistakes, not malicious code.

## ADR-031 The trace continues from the request to the worker
- **Context:** A request and the worker that later runs its tasks had different traces, because only database rows connect them.
- **Decision:** The run stores the W3C `traceparent` of the request that started it, and the worker runs each attempt in a span with that parent. Outbox events store the trace of the change that wrote them and carry it as a Kafka header. `TracingIT` sends the spans to a real Jaeger and reads them back.
- **Alternatives:** Span links instead of one trace (more exact for waits of hours, but harder to read, and most viewers show links poorly); the OpenTelemetry Java agent (cannot follow a value stored in PostgreSQL).
- **Consequences:** A run that waits a day for approval has a trace that lasts a day. The approval request keeps its own trace.

## ADR-032 Worker heartbeats in a table, and lag measured at the broker
- **Context:** No metric said how many workers were alive, and the Kafka client's own lag metric disappears when the consumer dies, which is when it is needed.
- **Decision:** Each worker writes `last_seen_at` every 5 s; one that is silent for 15 s is not counted. `ConsumerLag` asks the broker for the end of each partition and the group's committed position every 15 s.
- **Alternatives:** Prometheus' `up` (knows processes, not whether they run tasks); a Kafka lag exporter (one more service).
- **Consequences:** One small write per worker every 5 s. The table is for people only: leases still decide when a task is taken over.

## ADR-033 Overruling a rejection takes two people
- **Context:** ADR-024 stops the person who started a run from approving it. But an operator could retry a run that somebody else had rejected and then approve it alone.
- **Decision:** `ExecutionEngine.retry` remembers the latest person who retried a run that another person had rejected, and that person cannot approve it. The one who rejected it may change their mind.
- **Alternatives:** Nobody who retried may approve (blocks a two-person team after an ordinary failure); a rejected run can never be retried (a new run would be needed for a small correction).
- **Consequences:** Overruling needs an operator and another member who is not the starter. Otherwise, start a new run.
- **Update (28 December 2026):** Only the latest retrier is stored (`rejection_overruled_by`). If another operator retries the run again, the block moves to them, or is removed if nobody else ever rejected the run, and the earlier retrier may approve. The backend enforces the rule in `decideApproval`. One person alone still cannot overrule a rejection, and the starter stays blocked. The owner kept the code and corrected the documents, which had said that whoever retried is blocked. Since 30 December 2026 every such retrier stays blocked, see ADR-053.

## ADR-034 One node publishes outbox events at a time
- **Context:** ADR-013 promises order within a run, but `SKIP LOCKED` let a second node take the next batch and send a later event of the same run first.
- **Decision:** The publisher takes a transaction-level advisory lock; a node that does not get it tries again at the next interval.
- **Alternatives:** Locking per run (more parallel, but much more complicated); accepting the wrong order (events are only hints today, but future consumers would have to handle it).
- **Consequences:** More nodes do not publish faster. PostgreSQL releases the lock when a node dies.

## ADR-035 Demo accounts are opt-in
- **Context:** The default Flyway locations included `db/seed`, so every start on an empty database created an ADMIN account whose password is in the README.
- **Decision:** The default is `db/migration` only. The `demo` profile still loads the seed, and `ORCHESTRIX_FLYWAY_LOCATIONS` adds it locally. The sign-in page shows the demo accounts only when `/auth/options` says `demoAccountsEnabled`, which is true only in the `demo` profile.
- **Alternatives:** A migration that deletes the accounts (would change existing databases, including the live demo, without asking); a new `dev` profile (a second way to do what the setting already does); editing V100 (Flyway would refuse every database that has run it).
- **Consequences:** A database seeded earlier keeps the accounts until its owner disables them. The seed uses fixed ids, so it works only on a database without users.

## ADR-036 The workflow list is one query, with optional pages
- **Context:** The list ran two version lookups per workflow, 4,007 queries for 2,003 workflows, and always returned all of them.
- **Decision:** One query reads the workflows and both version numbers. `page` and `size` are optional, the body stays a plain array and the total is in `X-Total-Count`. The order is last updated first, then highest id, so equal times cannot move a workflow between pages.
- **Alternatives:** An object with `items` and `total` (breaks every existing caller); a default page when nothing is asked for (callers that need all workflows, such as the schedule form and `crash-demo.mjs`, would silently miss some); keyset paging (faster on very deep pages, but no page numbers, and sorting 2,003 rows takes under 1 ms); a new index (not needed at this size).
- **Consequences:** A caller without parameters can still ask for everything, now for one query instead of thousands. If a workflow is changed while someone is paging, it moves to the first page, so a row can repeat on the next page.

## ADR-037 NUL is refused at the edge, and an AI call is recorded before its answer is used
- **Context:** JSON can carry the NUL character (U+0000), but PostgreSQL cannot store it, so it ended in a 500. On an AI goal, or in the model's own answer, that happened after the call and rolled back its `ai_requests` row too, so the daily budget never saw the cost.
- **Decision:** One `RequestBodyAdvice` checks the body of every endpoint after Jackson has read it, and answers 400 with the field. Fields the API does not know are dropped by Jackson before that and are not checked; they are never stored. A model answer with NUL becomes a FAILED proposal (`MALFORMED_OUTPUT`). `ProposalService` commits the `ai_requests` row on its own as soon as the call returns, then saves the proposal in a second transaction.
- **Alternatives:** An annotation on every text field (easy to forget on the next one, and cannot see inside a workflow definition); removing the NUL silently (stores something the caller did not send); mapping the database error to 400 (the AI call would already be paid for, and real bugs would look like bad input); reserving the highest cost before the call (also covers a crash during it, but needs a clean-up for reservations left behind).
- **Consequences:** An `ai_requests` row can exist without a proposal. Each body is walked once more, at most 256 KB. A call is still not counted if the database is down when it returns.

## ADR-038 Sign-in holds no connection while it checks the password
- **Context:** The whole sign-in was one transaction, so each one kept a database connection during the BCrypt check, which is slow on purpose. With the default pool of 8, 19 sign-ins at once made every other request wait.
- **Decision:** `AuthController.login` is not transactional. It reads the user, gives the connection back, checks the password, and then reads the workspaces in a short read-only transaction. The login limit still counts an attempt before anything else.
- **Alternatives:** A larger pool (moves the limit, and the free database allows few connections); a limit on simultaneous password checks (would also protect the CPU, but adds a queue and a new setting for a problem not seen yet); a cheaper hash (weakens stored passwords).
- **Consequences:** A successful sign-in takes a connection twice, briefly. An account disabled during the check can still get a token, as before; `/me` and every workspace call check the account again. BCrypt still uses the same CPU, so sign-ins are not faster.

## ADR-039 Only worker nodes read task events from Kafka
- **Context:** `ORCHESTRIX_WORKER_ENABLED=false` switched off the poller but not the Kafka consumer, so with Kafka on an API-only node still ran tasks.
- **Decision:** `TaskEventConsumer` exists only when both Kafka and the worker are on. The outbox publisher stays on every node with Kafka on, because sending an event runs no task and any node can write one.
- **Alternatives:** Checking the setting inside the listener (the node would still join the consumer group, read events and drop them, so worker nodes would miss them); a separate setting for the consumer (a second switch that can contradict the first).
- **Consequences:** With Kafka on and no worker node, tasks wait and the consumer lag grows, as they already wait without Kafka.

## ADR-040 Compose passes settings by name, without defaults
- **Context:** The Compose service `app` received only the database settings and the Flyway locations. Everything else in `.env`, such as `ORCHESTRIX_JWT_SECRET` or `ORCHESTRIX_SELF_SERVICE=false`, was ignored without a message.
- **Decision:** `docker-compose.yml` lists each setting by name without a value. Compose takes the value from the shell, then from `.env`, and leaves the variable out of the container when neither has it, so `application.yml` stays the only place with defaults. The database address and the container port stay fixed.
- **Evidence:** One Docker page mentions only the shell for a name without a value, but the [precedence table](https://docs.docker.com/compose/how-tos/environment-variables/envvars-precedence/) (rows 10 and 11) includes `.env`. Real containers did the same with Compose 1.29.2, 2.0.1, 2.10.2, 2.20.3, 2.30.3, 2.40.3 and 5.8.1. `scripts/compose-env-test.mjs` (needs Compose 2.29.0 or newer) checks it in CI on the app image; `ComposeEnvironmentTest` compares the names with `application.yml`.
- **Alternatives:** `${NAME}` (passes an empty value when unset, which replaces the default); `${NAME:-default}` (a second copy of about 35 defaults that can drift); `env_file: .env` (hands the container everything in the file and ignores the shell, where the API keys belong).
- **Consequences:** A new setting needs a line in `docker-compose.yml`, and the test says so. Values that were ignored now count: a signing key under 32 bytes stops the container at startup. API keys are ordinary environment variables in the container and visible to anyone who can use Docker there; this is not secret management. Kafka settings are not passed, because the Compose broker advertises `localhost:9092`, which the container cannot reach.

## ADR-041 Rate-limit records are cleaned up by the calls themselves
- **Context:** `SlidingWindow` (sign-up, workflow changes, runs, tool and AI calls) and `LoginThrottle` kept an entry for every key ever seen. The times inside expired, but the key and its empty queue stayed until a restart, so memory grew with every new address or email.
- **Decision:** At most once per window (1 minute, or 15 minutes for sign-in), a call also removes every key whose times have all expired. `SlidingWindow` now takes one lock for the whole call, as `LoginThrottle` already did: without it, a cleanup could remove a queue while another call adds to it, and that call would not be counted. The limits and the answers stay the same.
- **Alternatives:** A `@Scheduled` job (one more job, only needed to free memory on a node that gets no calls); a cache library such as Caffeine (a dependency for about ten lines); a maximum number of keys (would need a rule for which active limit to forget, which an attacker could use to clear a block); Redis (would also share the limits between nodes, but that is a different problem).
- **Consequences:** Expired entries stay until the next call to the same limiter. There is still no hard maximum: a flood from very many addresses within one window is kept for up to two windows. The call that cleans up takes longer, a few milliseconds for 100,000 keys on an idle test machine. The times come from the system clock, which can be set back: the limits still hold, but blocks last longer by that much and the cleanup waits as long. Accepted, because a monotonic source would replace the `Clock` the tests control for a rare event.

## ADR-042 The Operations page reads the workers from the heartbeat table
- **Context:** `/admin/workers/health` described only the worker inside the node that answered. With several nodes the page showed one of them, and an API-only node showed its own switched-off worker while others were running tasks.
- **Decision:** The answer gets one more field, `workers`: every row of `worker_nodes` (ADR-032), with `alive` decided by the database clock and the same 15 s as the metrics. The existing fields stay. The page lists all workers first and shows the `local*` values under "Node that answered this page".
- **Alternatives:** Asking every node over HTTP (needs addresses, timeouts and a rule for nodes that do not answer); writing processed counts and busy slots into the heartbeat too (a migration and more writes for numbers the metrics already have); removing the `local*` fields (breaks callers, and the crash demo reads one).
- **Consequences:** Last poll, tasks processed and busy slots are still known only for the node that answers. A killed worker looks alive for up to 15 s, then stays listed as not responding until a living worker removes it an hour later. Operators of every workspace see the ids and slots of all workers, because workers are shared; tasks per worker stay limited to their own workspace. The owner accepted this as a security limitation of the MVP, because a real boundary needs a platform-level role that also covers the `local*` fields and the metrics (threat model, known gaps).

## ADR-043 The run page draws the flow itself, without a graph library
- **Context:** The run page listed tasks and their dependencies in a table, so a reader had to work out the order, what runs now and what comes next.
- **Decision:** A view-only picture with a "Now" and a "Next" sentence, built in the browser from the run the page already loads. `flow.ts` holds the rules and the layout as plain functions; `FlowDiagram.tsx` draws them. A blocked task is shown as next only when everything it still waits for is in progress, which follows `ExecutionEngine.advance`. A task stands one column after its last dependency, and an arrow that skips a column gets its own lane there, so it never crosses a box. Rows are chosen so that arrows between boxes stay straight where possible. Red means danger or failure across the whole UI, orange means running and amber means waiting.
- **Alternatives:** React Flow, or a layout library such as dagre (made for editing or much larger graphs; a run has at most 25 tasks in 10 columns); a "next" field in the API (more to keep compatible, for something the statuses already say).
- **Consequences:** The rule for "next" exists twice, in Java and in TypeScript. If scheduling changes, both must. The page polls every 1.5 s, so a task that takes less can go from "next" to "done" without being seen running. Large workflows scroll sideways.

## ADR-044 The workflow detail lists versions without their definitions
- **Context:** `GET /workflows/{id}` returned every version with its full definition. The 64,000-character limit was checked only when stored JSON was read back, so drafts of up to about 256 KB could be saved. With a 256 MB heap, 120 such versions and four requests at once ran the server out of memory.
- **Decision:** The detail lists version summaries, selected without the large columns. `GET /workflows/{id}/versions/{versionNumber}` returns one version in full, and the page loads only the one on screen. The limit is checked in one place, on the compact JSON, before a definition is stored. Reading stored JSON has no size check: PostgreSQL returns it with extra spaces, so a definition accepted at the limit would fail later.
- **Alternatives:** Pages of full versions (still large, and the page needs one definition at a time); an optional parameter that leaves the definitions out (the default would stay unsafe); refusing larger drafts stored earlier (a workflow cannot be deleted, so they would stay unusable).
- **Consequences:** The answers of `GET /workflows/{id}` and `POST /workflows` no longer contain `definition` and `validationErrors`; other clients must ask for the version. A browser tab opened before the update needs a reload.

## ADR-045 Stopping a run locks its waiting tasks
- **Context:** ADR-004 left a race between a claim and a cancel to the `@Version` column and three tries. Every claim that commits between the cancel's read and its write costs one try. A run may have 25 tasks and a finished task triggers the next claim at once (ADR-019), so with short tasks all three tries failed: the cancel was refused, or a permanent failure was lost until lease recovery.
- **Decision:** Everything that stops a run goes through `ExecutionEngine.cancelWaitingTasks`. After the run lock, it reads the tasks that have not started with `FOR NO KEY UPDATE`, in id order, and cancels what it gets. While the run lock is held, only a claim can change such a task, and a claim cannot take a locked row. So the tasks cannot change between the read and the write. RUNNING tasks are not locked, so lease renewals do not wait.
- **Alternatives:** More tries or a pause between them (the race stays, and it only fails less often). Claims that also lock the run (every claim of a run would then compete with every result of that run, and it reverses the lock order: task first, then run). One bulk `UPDATE … RETURNING` (equally safe, but it bypasses `TaskStatus.canTransitionTo` and has to maintain `version` by hand). Committing CANCELLED on the run first and the tasks later (a crash in between leaves a finished run with open tasks).
- **Consequences:** Stopping a run waits for the claims in progress, at most once per waiting task, while it holds the run lock. Before, its `UPDATE` waited for the same rows. Claims of other runs are not blocked. `@Version` and `ConcurrencyRetry` stay for the races that remain, such as a lease renewal during lease recovery. A new operation that stops a run must use the same method.

## ADR-046 One rule for email identity, in Java
- **Context:** Sign-in, the sign-in limit, registration and adding a member each prepared an email address in their own way, and the account lookup left part of the comparison to the database, where it depends on the locale.
- **Decision:** `EmailAddress.canonical` (no surrounding spaces, lower case, independent of the locale) is the only rule. Accounts were already stored in this form. Every lookup compares it exactly. Registration also keeps its case-insensitive check, as an extra guard against near-duplicates.
- **Alternatives:** `citext` or a unique index on an expression (a migration, and the rule still depends on the database's locale); Unicode case folding or normalization (stored addresses would have to be rewritten, and two accounts could become one).
- **Consequences:** No migration. A row written by hand with capitals is not found any more; the application never writes one. The unique constraint protects the canonical form. The case-insensitive check runs in the application and is not atomic, so it does not guarantee that every near-duplicate spelling is refused: two simultaneous registrations with near-duplicate addresses can still both succeed. This change does not fix that. Closing it would need a database constraint and a migration.

## ADR-047 Compose publishes every port on loopback, and there are no default passwords
- **Context:** Compose published every port on all network interfaces: PostgreSQL, Kafka, the app, Prometheus, Grafana and Jaeger. The PostgreSQL superuser and the Grafana admin had default passwords that are in this public repository, and the broker, Prometheus and Jaeger ask for no sign-in. Anyone who could reach the computer could read and change the whole database.
- **Decision:** Every port is published on `127.0.0.1`. `ORCHESTRIX_DB_PASSWORD` has no default: Compose stops and names it, and the backend starts without a password, which PostgreSQL refuses. Grafana creates no admin account and its sign-in is off; the read-only view stays open, and dashboards are changed in their files. Kafka's listeners and its advertised address `localhost:9092` did not change, because clients on the host already used it. Containers reach each other over the Compose network, not over the published ports.
- **Alternatives:** Only the address, keeping the default passwords (one wrong port line would open the services again); a required Grafana password (Compose checks every setting for every command, so people who never start Grafana would need it too); a generated database password (a script to maintain, and the backend needs the value too); letting the backend read `.env` (its other settings would then change local runs and tests); authentication or TLS for Kafka, Prometheus and Jaeger (certificates and accounts for services that only this computer can reach).
- **Consequences:** One setup step before the first start, and the backend's shell needs the password as well. Every `docker compose` command needs it, even `stop`. Old volumes keep the old password until it is changed by hand (runbook). Nobody can edit dashboards in the browser. The app in Compose cannot be opened from another device. On Linux, Prometheus needs another target for the app container. The application still uses the superuser account.

## ADR-048 An AI call is reserved at its highest price before it starts
- **Context:** The daily AI budget was compared with the cost of finished calls, and a cost was saved only after the model had answered. Calls that ran at the same time did not see each other. In a test with a budget of 0.15 and 0.12 left, five parallel calls of 0.12 were all accepted: 0.63 in total.
- **Decision:** `AiBudget.reserve` locks the workspace row, adds up today's `ai_requests`, refuses the call if its highest price does not fit, and otherwise inserts it as PENDING at that price. This commits before the model is called. `AiBudget.settle` then replaces the price with the real estimate, once. If the call may have been billed but nobody knows how much (timeout, refusal, interruption, unreadable answer), it keeps the highest price. An error that the provider reported (rate limit, credentials, HTTP error) costs 0: Anthropic says it generally does not charge for failed requests. That is only safe if no earlier attempt of the same call may have been billed, so the SDK's automatic retries are off (`maxRetries(0)`). A request can still be sent again in three cases: the HTTP client below the SDK does it after a redirect or a 503 with `Retry-After: 0`, and the SDK does it once after a 401 if the credentials come from an Anthropic profile (for example, one created with `ant auth login` from the `ant` command line tool) or from workload identity federation, not from `ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN`. The first attempt then ended with an HTTP answer, which this application counts as 0 anyway, so no lost connection is hidden. An HTTP answer does not prove that nothing was billed, and if the second attempt succeeds, the first one's error is not recorded. The UTC day is read after the lock, and a call counts for the day it was reserved on.
- **Alternatives:** One `INSERT … SELECT` that checks the sum (tried: two open transactions do not see each other's row, so both insert); a counter table (the amount would exist twice, and a crash needs cleanup); SERIALIZABLE (needs retries); an advisory lock (the workspace row already serves); a Java lock (one node only); holding the lock during the call (up to 30 s, one call at a time); releasing old PENDING rows with a job (the provider may have billed them); keeping the SDK's retry and counting every rate limit or HTTP error at the highest price (a provider outage would use up the budget).
- **Consequences:** The recorded total of a workspace and day cannot go over the budget through parallel calls, on any number of nodes, as long as no call costs more than its reservation. It is still an estimate and not the provider's bill ([limits](docs/known-limitations.md#simplifications-in-the-mvp)). A brief provider error is not tried again automatically. Calls are refused earlier than before, and sometimes only until a running call ends; the message says which. A crash during a call blocks its highest price until the UTC day ends. Reservations and member changes of one workspace wait for each other for a few statements. V12 lets `ai_requests.status` be PENDING. Going back to an older version needs one setting if the database has the demo accounts ([runbook](docs/runbook.md#going-back-to-an-older-version)).
- **Update (30 December 2026):** The HTTP client no longer repeats a request after a redirect or a 503, two of the three cases above (ADR-049). The 401 case remains.

## ADR-049 The HTTP client may not repeat an AI request
- **Context:** ADR-048 switched off the SDK's retries, but the HTTP client below the SDK (OkHttp) has its own rules. It repeats a POST after a 307 or 308 redirect and after a 503 with `Retry-After: 0`. Against a local server, one AI call became up to 21 requests, while `ai_requests` recorded one. ADR-048 had accepted this, because each repeat follows an HTTP answer.
- **Decision:** `SendOnceBody` marks the request body as not repeatable, through the SDK's interceptor. OkHttp then hands the first answer back instead of sending the body again. Redirects are also off for this call, because a 302 would be followed as a GET. Such an answer is recorded as `PROVIDER_ERROR` with cost 0, like any other HTTP error.
- **Alternatives:** Only `followRedirects(false)` (does not cover the 503 rule, for which OkHttp has no setting); an own HTTP client behind the SDK's interface (more code to maintain); removing the `Retry-After` header in an interceptor (the SDK's interceptors run above OkHttp, too late).
- **Consequences:** A 503 that a repeat would have solved is now an error, and the user sends the goal again. The behaviour depends on how OkHttp treats such a body, so `AnthropicNoRetryIT` must pass after every update of the SDK. A 401 with an Anthropic profile or workload identity can still be sent again by the SDK (ADR-048).

## ADR-050 Spring Boot 4.2, still with Jackson 2
- **Context:** Free support for Spring Boot 3.5 ended on 30 June 2026. 11 of the 24 scanner reports for the application had no free fix, and development is about to stop, so the version that stays should be supported for as long as possible.
- **Decision:** Spring Boot 4.2.1, supported until 31 December 2027. JSON stays on Jackson 2 through `spring-boot-jackson2` and `spring.http.converters.preferred-json-mapper: jackson2`: the code and the Anthropic SDK use its classes, and workflow definitions are stored in the form it writes. The Kafka client comes with it as 4.4.0, so the optional broker is 4.4.0 as well. `lz4-java` and `snappy-java` are set to versions without known reports.
- **Alternatives:** Staying on 3.5.16 (no more free fixes); 4.1 (support ends five months earlier); Jackson 3 in the same change (more than 40 files, and it can change the stored JSON without a compile error).
- **Consequences:** In the Java files of the application only a comment changed. Error answers that Spring writes no longer contain `type` (it was always `about:blank`) nor `instance`; status, title, detail and `errors` are the same. The tracing address is now `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT`; Spring Boot ignores the old name without a warning, so a setup that still uses it exports no traces. Metrics named `*_active_seconds` are no longer exported; the dashboard did not use them. There is no migration, and the previous version starts on the same database. `spring-boot-jackson2` is deprecated, so the move to Jackson 3 is still to be done.

## ADR-051 Every AI call opens its own connection
- **Context:** The HTTP client keeps a connection open after a call and uses it for the next one. If the server has closed it in between, the client only notices when it sends. Normally it then opens a new connection and repeats the request, but repeats are switched off (ADR-048, ADR-049). In a reliability test with a local server that closes idle connections after about 5 s and a call every 10 s, nearly every second call failed within milliseconds. Each one was recorded as `TIMEOUT` at the highest price although the server had never received it, and the circuit breaker opened again and again.
- **Decision:** The AI client keeps no idle connections. A call never starts on a connection that may already be closed, and the rule "one call, at most one request" stays as it is.
- **Alternatives:** Allowing a repeat when nothing was sent (the client cannot say this reliably); a shorter keep-alive time (depends on a server setting we do not know); checking the connection first (OkHttp does this only after 10 s without use).
- **Consequences:** Each AI call pays for a new connection and TLS handshake, a small part of a call that takes seconds. How long Anthropic keeps connections open was not measured, so how often this happened with the real service is unknown. `AnthropicNoRetryIT` covers it.

## ADR-052 A token is valid only while its session exists
- **Context:** A token was valid for 8 hours whatever happened. Signing out only removed it from the browser, so a copied token went on working. A disabled account was refused, but its old tokens worked again once it was enabled, and a new password did not end them.
- **Decision:** Signing in writes a row in `user_sessions`, and its id is in the signed token. `SessionFilter` looks the row up for every request; without it the token counts as no token (401). Signing out deletes the row. A database trigger deletes all rows of an account when its password or status changes, because these changes are made with SQL. `SessionStore.open` locks the account row, so a sign-in that has passed the old password cannot leave a session behind a change that happens at the same time.
- **Alternatives:** A list of revoked tokens (it needs a second mechanism for "all tokens of this account"); a version number on the account (one mechanism, but signing out on one device signs out all, and the demo accounts are shared); short tokens with refresh tokens (a copied token works for minutes more, and the page needs more code); server sessions with cookies (then CSRF protection is needed, and the whole sign-in changes).
- **Consequences:** The token alone no longer proves anything, so this is no longer stateless: each request costs one more lookup by primary key. The application already needed the database for each request, to read the role. If the database is away the answer is 503, not 401. All users have to sign in once after this update. There is no page that lists sessions.

## ADR-053 Nobody approves what they shaped
- **Context:** ADR-024 and ADR-033 refused only the starter and the latest person who had overruled a rejection. On 28 December the owner chose to document the open paths instead of closing them. On 30 December, after an outside review named them as the main gap in the approval gate, the owner changed that choice.
- **Decision:** `ApprovalRule` also refuses the author and the publisher of the version that runs, the last person who changed the schedule, and everyone who ever overruled a rejection of this run. The last two are rows in `approval_exclusions`, which are only added. The run shows the reason to the person who looks at it, from the same method that decides.
- **Alternatives:** Reading the audit trail for each decision (no new columns, but then a retention rule could change who may approve); blocking only authors (leaves the schedule path); a separate approver role (still allows one person to do both).
- **Consequences:** A run may need three people: one who wrote the workflow, one who started it, one who approves. In a team of two, the author starts the run. The rule compares accounts, so one person with two accounts gets around it. An older application version checks only the old rule; the old column is still written for it.

## ADR-054 Several nodes behind nginx, on one computer
- **Context:** Nodes were built to share nothing but PostgreSQL, but the API had only been run as one process, without a load balancer.
- **Decision:** `docker-compose.scale.yml` starts two API and two worker containers behind nginx, and `scripts/multi-instance-test.mjs` checks sign-in, sign-out, approvals, idempotent starts, schedules and the loss of one API container. With `--kafka` the nodes also share one broker. It is a test setup. The hosted demo stays one container.
- **Alternatives:** Sticky sessions (hide the state this test should find); Kubernetes (a lot to operate, and on one computer it proves nothing more).
- **Consequences:** nginx repeats a request on the other node only when it is safe: a GET, or a request that never reached a node. For a POST that was already sent it returns the error, and the client repeats it with the same `Idempotency-Key`. The limits kept in memory (sign-in attempts, starts and AI calls per minute) apply to each node, so two nodes allow twice as much. PostgreSQL, nginx and the computer are still single points of failure.
