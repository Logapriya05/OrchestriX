# Daily log

## Status

| Work package | Status | Evidence / remaining issue |
|---|---|---|
| WP1 Foundation: Spring Boot, PostgreSQL, Flyway, Compose, env template, CI, health | Verified | App starts; `/actuator/health` UP; CI workflow added |
| WP1 Identity, workspace membership, scoped authorization | Verified | `ApiIT` (401/403/404 cases), `ExecutionEngineIT.workflowsAreInvisibleAcrossWorkspaces` |
| WP1 Schema: definitions, versions, executions, tasks, dependencies, approvals, audit, outbox, AI | Verified | Flyway V1–V4, `ddl-auto=validate` passes |
| WP1 Workflow create/get/version APIs + React list/detail | Verified | API tests, browser run (screenshots) |
| WP2 DAG validation | Verified | `WorkflowValidatorTest` (11), cyclic publish 422 in `ApiIT` and smoke test |
| WP2 Deterministic scheduler | Verified | `diamondRunsInDependencyOrderAndPassesData` |
| WP2 Atomic claims with lease | Verified | `concurrentWorkersNeverClaimTheSameTask` (6 threads, 20 tasks) |
| WP2 Tool registry (4 safe tools) | Verified | `ToolHandlersTest` |
| WP2 Execution status/timeline APIs + React | Verified | `ApiIT`, smoke test, screenshots |
| WP3 Retry/backoff, lease recovery, cancel, audit | Verified | 8 engine ITs covering each path |
| WP3 Outbox | Verified | Rows written transactionally; publisher + Kafka consumer + inbox in Phase 2 (`KafkaEventPathIT`, `OutboxPublisherIT`) |
| WP3 AI gateway + fake provider + proposal review | Verified | 4 proposal tests in `ApiIT`, smoke test |
| WP3 Human approval gate | Verified | approve and reject ITs, smoke test |
| WP3 Smoke test | Verified | `node scripts/smoke-test.mjs` → 26/26 PASS |

## 2026-12-21

**Done**
- Audited: no OrchestriX repository existed; created `Logapriya05/OrchestriX` (private, owner created it) and built from scratch, reusing NEXORA's conventions (Spring Boot 3.5.16, Java 21, Flyway seed folder, Problem Details, opt-in DB tests).
- Backend: all three work packages (see table). Frontend: login, workflows, versions, runs with live polling, approvals, timeline, AI proposals, operations.
- Docs: README, DECISIONS (11 ADRs), architecture, API examples, known limitations, handoff.

**Commands run and results**
- `./mvnw -B test` → 27 tests, 0 failures.
- `ORCHESTRIX_IT_DB=true ./mvnw -B verify` (PostgreSQL 16) → 27 unit + 27 integration tests, 0 failures, BUILD SUCCESS.
- `npm run lint` → 0 warnings; `npm run build` → success.
- `node scripts/smoke-test.mjs` against the running app → SMOKE TEST PASSED (26 checks).
- GitHub Actions run 50876216779 → backend (27 unit + 27 integration on PostgreSQL service) and frontend jobs green.
- Headless Chrome walkthrough of the UI (create → validate → publish → run → approve → completed; AI proposals; operations) → no console errors; screenshots in `docs/screenshots/`.

**Not verified**
- Docker Compose itself was not run in the build environment (no Docker daemon there); PostgreSQL 16 was run directly instead. Run `docker compose up -d db` on the laptop to confirm.

**Next**
- Phase 2 item 1: Testcontainers for the integration tests (removes the opt-in switch), then the outbox publisher + Kafka consumer with an inbox table.

## 2026-12-21 (Phase 2, part 1)

**Done**
- Testcontainers replaced the opt-in `ORCHESTRIX_IT_DB` switch (ADR-012). CI no longer starts a PostgreSQL service.
- Outbox publisher, Kafka consumer and `inbox_events` dedup (V5), all optional behind `ORCHESTRIX_KAFKA_ENABLED` (ADR-013). Compose profile `kafka` adds a KRaft broker capped at 640 MB.
- Fixed while testing: the claim-by-id query bound its parameters in the wrong order, and the inbox row was first written in a separate transaction from the claim, so a failed claim was later treated as a duplicate. Both now happen in one transaction.

**Commands run and results**
- `./mvnw -B verify` with Docker → 27 unit + 32 integration tests (ApiIT 11, ExecutionEngineIT 16, KafkaEventPathIT 3, OutboxPublisherIT 2), 0 failures, BUILD SUCCESS.
- `docker compose up -d db` → healthy; app jar started with Kafka disabled → `/actuator/health` UP, no Kafka connection attempts in the log.
- `docker compose --profile kafka config -q` → valid.

**Not verified**
- The compose `kafka` service itself was not started (the same image ran under Testcontainers).

**Next**
- Real AI provider adapter behind `AiGateway` (fake stays the default), then Resilience4j, metrics and tracing.

## 2026-12-21 (Phase 2, part 2)

**Done**
- Optional Anthropic adapter behind `AiGateway` using the official Java SDK (ADR-014); fake provider stays the default. Per-workspace AI rate limit (429), served model and estimated cost stored per request.
- Fixed test isolation exposed by the new test class changing the run order: the Kafka test context now closes after its class, and each Kafka test uses its own outbox id range.
- Fixed CI: a step name with an unquoted colon made the workflow file invalid (run 50882175120 had no jobs).

**Commands run and results**
- `./mvnw -B verify` with Docker → 36 unit + 33 integration tests, 0 failures, BUILD SUCCESS; then `AnthropicAiGatewayTest` re-run after one more test was added → 8/8.
- App started with `ORCHESTRIX_AI_PROVIDER=anthropic` and no key → health UP; a proposal request is stored as FAILED with a recorded error instead of crashing (this first exposed a missing `@Autowired` on the adapter constructor, now fixed).

**Not verified**
- No call to the real Anthropic API was made (no key in the build environment, and it would be billed).

## 2026-12-21 (Phase 2, part 3)

**Done**
- Micrometer metrics at `/actuator/prometheus`, OpenTelemetry tracing hooks, Resilience4j circuit breaker around AI calls (ADR-015). Optional Prometheus + Grafana compose profile with a provisioned "OrchestriX operations" dashboard.

**Commands run and results**
- `./mvnw -B verify` with Docker → 37 unit + 35 integration tests (new `ObservabilityIT`: Prometheus output, breaker opens after provider timeouts), 0 failures.
- `docker compose --profile observability up -d` + backend jar + `node scripts/smoke-test.mjs` → smoke test passed; Prometheus target `up`; every dashboard query evaluated without error (zeros only where nothing happened: no lease recoveries, no AI cost with the fake provider); Grafana 12.1.1 healthy with the dashboard provisioned; screenshot in `docs/screenshots/grafana-operations.png`.

**Not verified**
- Span export to a real OTLP collector.

## 2026-12-21 (Phase 2, part 4)

**Done**
- Threat model with a control and a test per threat (`docs/threat-model.md`): new `ThreatModelIT` (7 tests) and `ProposalOutputLimitsIT` (3 tests).
- Request bodies capped at 256 KB before parsing (413). A blank or missing model output is now `MALFORMED_OUTPUT` (it was reported as `OUTPUT_TOO_LARGE`).
- RAG considered and not added (ADR-016).

**Commands run and results**
- `./mvnw -B verify` with Docker → 37 unit + 45 integration tests, 0 failures, BUILD SUCCESS.

**Next**
- Phase 2 is complete apart from the items listed in known-limitations.md. Suggested next: login rate limiting, an evaluation set for AI proposals, then the next project's MVP.

## 2026-12-22

**Done**
- Login brute-force protection: sliding-window limits per account (5) and per IP (20) per 15 minutes, 429 with `Retry-After`; successful login clears only the account counter. Unknown emails now run a dummy bcrypt check so timing does not reveal which accounts exist. `Retry-After` is also sent on the AI rate limit.
- AI proposal evaluation set: 16 cases (single tool, chains, approval, unsafe, impossible, invalid structure) and `ProposalEvalIT`, scoring schema validity, task selection, parameter correctness, unsafe rejection and approval compliance, with a Markdown/JSON report in `target/eval/`.

**Commands run and results**
- `./mvnw -B verify` with Docker → 41 unit + 48 integration tests, 0 failures, BUILD SUCCESS.
- `ProposalEvalIT` with the fake provider → 100% on all five metrics. Sanity check: changing one expected parameter made it fail (parameterCorrectness 90.9%); the dataset was restored.

**Not verified**
- Evaluation with a real model (needs a key; billed).

## 2026-12-22 (branding)

**Done**
- UI uses the OrchestriX logo (login page, header, browser tab) and a palette sampled from it: red, orange, amber and espresso brown, defined as CSS variables in `frontend/src/index.css`.
- Because red is now the brand color, destructive buttons are outlined, Approve is brown and failed badges are solid red. Success badges stay green.
- README screenshots retaken; the header no longer overflows on phone widths.

**Commands run and results**
- `npm run lint`, `npm run build` → clean. `node scripts/smoke-test.mjs` → passed.

## 2026-12-22 (time limits)

**Done**
- Overall run timeout (default 72 h → TIMED_OUT) and approval expiry (default 24 h → approval EXPIRED, run FAILED), migration V6, `DeadlineJob`, both limits shown on the run page. See ADR-017.
- Flyway `out-of-order` enabled so databases created before V6 can upgrade past the V100 seed.

**Commands run and results**
- Backend suite → 41 unit + 56 integration tests passing (8 new in `DeadlineIT`). Docker Hub was rate-limiting the PostgreSQL image, so locally this ran against an installed PostgreSQL 16 from a scratch copy; Testcontainers runs it in CI.
- Upgrade check: a waiting run created by the previous build got both limits after V6. `node scripts/smoke-test.mjs` → passed. With a 12 s limit an approval expired in the running app.
- `npm run lint`, `npm run build` → clean.

## 2026-12-22 (live demo preparation)

**Done**
- One Docker image for the API, worker and UI, a `demo` profile with three sample workflows, `render.yaml` for a free Render service, and steps in `docs/deployment.md` (ADR-018).
- CI builds the image and runs the smoke test against it with a 512 MB limit.

**Commands run and results**
- `mvn -B verify` with Docker → 41 unit + 51 integration tests, 0 failures. `npm run lint`, `npm run build` → clean.
- Image with 512 MB: smoke test passed, about 250 MB used. Limited to 0.1 CPU, it started in 65 s with the class data archive and 103 s without it.

**Not verified**
- A real deployment on Render and Neon (needs the owner's accounts).

## 2026-12-22 (parallel workers, lease renewal, cron schedules)

**Done**
- `WorkerPool`: up to 4 tasks at once per node (2 in the demo profile), one lease owner per slot, graceful shutdown. ADR-019.
- Lease renewal while a tool runs; the tool is interrupted when its lease is lost. ADR-019.
- Cron schedules: migration V7, `/api/v1/schedules`, `ScheduleJob`, Schedules page, "scheduled for" on runs. ADR-020.

**Commands run and results**
- `mvn -B verify` with Docker → 52 unit + 76 integration tests, 0 failures (new: `CronScheduleTest`, `WorkerPoolIT`, `ScheduleIT`).
- Two backend processes on one database: `node scripts/smoke-test.mjs` → passed (30 checks); an every-minute schedule fired once per minute for the two minutes observed, and both processes ran tasks.
- Schedules page used in a browser (create, turn off, delete). `npm run lint`, `npm run build` → clean.

**Not verified**
- Killing a worker process in the middle of a tool: the built-in tools finish too quickly. Lease expiry and takeover are covered by integration tests that simulate it.
- Throughput with different slot counts has not been measured.

## 2026-12-22 (real email step)

**Done**
- `email.send` step through Resend, with a delivery ledger (migration V8) and the provider's idempotency key so a retry cannot send twice (ADR-021). Off by default, fixed recipient list, always needs approval, never available in the `demo` profile.
- The approval card on the run page now shows what is being approved, including the recipient and the final text.

**Commands run and results**
- `./mvnw -B verify` with Docker → 43 unit + 68 integration tests, 0 failures. `npm run lint`, `npm run build` → clean.
- Running app against a local stand-in for Resend: killed the process (`kill -9`) after the provider had accepted the email and before it answered. After a restart the run completed on attempt 2: 2 requests, 1 email.

**Not verified**
- A send through the real Resend API (needs the owner's key).

## 2026-12-22 (worker crash demo)

**Done**
- `scripts/crash-demo.mjs`: one API and three worker processes, a live page with a kill button, and an `--auto` mode that checks the result. Video and explanation in `docs/crash-demo.md`.
- Fixed late lease recovery on busy workers (ADR-022).

**Commands run and results**
- `node scripts/crash-demo.mjs --auto` → before the fix: 32/32 tasks, takeover 27.0 s after the kill. After it, four runs: 32/32 tasks each, takeover 8.0 to 10.9 s.
- `mvn -B verify` with Docker → 42 unit + 60 integration tests, 0 failures.

**Not verified**
- The demo script was run on Linux only, not yet on Windows.

## 2026-12-22 (pull requests 4 to 7 combined)

**Done**
- Merged the four branches into one and resolved their conflicts.
- Crash demo adapted to worker slots: a lease owner is now `worker-id#slot`, which the script did not recognise. It runs one task per worker, as in the video.
- The cron schedule job got its own scheduler thread (pool size 5), and the scheduler decision was renumbered to ADR-022.

**Commands run and results**
- `./mvnw -B verify` with Docker → 55 unit + 86 integration tests, 0 failures. `npm run lint`, `npm run build` → clean.
- `node scripts/crash-demo.mjs --auto` → 32/32 tasks, each with one recorded result; takeover 11.1 s after the kill, with other processes running on the same machine.
- `demo` profile started on a database created by the previous version: V7 and V8 applied, `node scripts/smoke-test.mjs` → 30/30.

## 2026-12-22 (README)

**Done**
- README rewritten: live demo, crash recording, measured results and an architecture diagram come first; setup and API details follow.
- Added the two open defects (self-approval, lease recovery of unsafe tools) to `docs/known-limitations.md`.

**Not verified**
- The numbers were measured before the four pull requests were combined and have not been repeated on `main`.

## 2026-12-23 (slow claim query)

**Done**
- Rewrote the claim query and replaced its index (V9, ADR-023). `scripts/claim-plan.sql` now compares the old and new plans; explanation in `docs/claim-query.md`.

**Commands run and results**
- `mvn -B verify` with Docker, with V10 merged in → 60 unit + 110 integration tests, 0 failures (2 new in `ClaimQueryIT`).
- `node scripts/load-test.mjs --burst 2000`, five times before and five times after → median 3,580 to 4,762 runs/min, worst 1,542 to 4,518.
- The first version (index and subquery only) still sorted the queue right after a burst; a repeat of the load test showed it, and planner settings for the claim transaction fixed it.
- V9 applied to a database already at V10, and `node scripts/smoke-test.mjs` passed on it (run before the planner settings were added).

## 2026-12-23 (remaining checklist items)

**Done**
- The person who started a run can no longer approve it (ADR-024). The demo offers a switch to the second account.
- A task that is unsafe to repeat fails with `OUTCOME_UNKNOWN` after a crash instead of running again (ADR-025).
- Limits per workspace and tool, a daily AI budget, declared tool outputs, and the history of every attempt (ADR-026).
- Event version, dead-letter topic, and events Kafka can never accept are set aside (ADR-027, migration V10).
- Old runs and events are deleted (ADR-028). Sign-up, workspaces and members, off in the demo (ADR-029).
- Liveness and readiness checks, run and task ids in log lines, JSON logs in the demo, `app` service in Compose, crash demo in CI.
- New documents: failure table, operator guide, data retention, state and sequence diagrams, JSON Schema, study notes.

**Commands run and results**
- `mvn -B verify` with Docker → 60 unit + 108 integration tests, 0 failures, 0 skipped. `npm run lint`, `npm run build` → clean.
- `node scripts/smoke-test.mjs` → passed in the default and `demo` profiles, and against the Compose `app` service.
- `node scripts/crash-demo.mjs --auto` → 32/32 tasks, takeover 11.2 s after the kill.
- `demo` database created by the previous version: V10 applied, its runs kept, smoke test passed.
- Browser run: sign-up, members, workspace, approval by the second demo account.

**Not verified**
- The Docker image was not built here (no npm access inside the build); the Compose check used an image with the same jar. CI builds the real one.
- Backup and restore steps in the operator guide; behaviour while PostgreSQL is down.
- The real AI provider and the real Resend API (need the owner's keys).

## 2026-12-23 (last partial checklist items)

**Done**
- Tools declare output types, audited fields and their own credentials (ADR-030).
- One trace from the request to the worker, checked with a real Jaeger; Jaeger added to the `observability` profile (ADR-031).
- Worker heartbeat with "workers alive" and "slots" metrics; Kafka lag measured at the broker, with a test where it grows (ADR-032).
- Prompt-injection tests with a model that obeys the attacker, and instructions inside tool output. A goal can no longer close its own `<goal>` tag.
- Five problems found while reviewing the engine: a reused Idempotency-Key for another workflow now gives 409; overruling a rejection takes two people (ADR-033); parallel login guesses no longer pass the limit; one node publishes events at a time (ADR-034); AI calls that time out are stopped and counted in the budget.
- Migration V11.

**Commands run and results**
- `mvn -B verify` with Docker → 65 unit + 122 integration tests, 0 failures, 0 skipped. `npm run lint`, `npm run build` → clean.
- `node scripts/smoke-test.mjs` → 31 checks passed in the default and `demo` profiles, the default one on a database made by the previous version.
- `node scripts/crash-demo.mjs --auto` → 32/32 tasks, takeover 8.1 s after the kill.

**Not verified**
- The real AI provider and the real Resend API (need the owner's keys).

**Tried afterwards**
- PostgreSQL killed for 20 s and for 45 s with 8 runs in progress: all runs completed. Requests now get 503 with `Retry-After` instead of 500 when the database cannot be reached.
- Backup and restore: every table identical, and the smoke test passed on the restored database.
- Grafana dashboard opened with real data, including the three new panels.

## 2026-12-28 (M-1: demo accounts are opt-in)

**Done**
- A default start no longer creates the demo accounts; the `demo` profile and `ORCHESTRIX_FLYWAY_LOCATIONS` still do (ADR-035). Existing databases keep theirs. The sign-in page shows them only in the `demo` profile (`demoAccountsEnabled` in `/auth/options`).

**Commands run and results**
- `mvn -B verify` with Docker → 65 unit + 127 integration tests, 0 failures, 0 skipped; one more integration test was added afterwards and passed. `npm run lint`, `npm run build` → clean.
- `node scripts/smoke-test.mjs` → 31 checks passed with the setting and with the `demo` profile. `node scripts/crash-demo.mjs --auto` → 32/32 tasks.

## 2026-12-28 (M-2: workflow list)

**Done**
- The workflow list runs one query instead of two per workflow, and has optional pages (ADR-036). The Workflows page shows 50 at a time.

**Measured** (one 4-CPU container, 2,003 workflows with 3 versions each, local PostgreSQL 16, three alternating rounds of 15 requests after warm-up; ranges are the three medians)

| Request | SQL queries | Time | Body |
|---|---|---|---|
| Before: full list | 4,007 | 393 to 443 ms | 417 KB |
| After: full list | 1 | 20 to 30 ms | 417 KB, byte for byte the same |
| After: first page of 50 | 2 | 11 to 14 ms | 10 KB |

The audit's 1.5 s was measured on another day and machine state, so it is not comparable with these numbers.

**Commands run and results**
- `mvn -B verify` with Docker, in two halves → 65 unit + 144 integration tests, 0 failures, 0 skipped. `npm run lint`, `npm run build` → clean.
- With the two lookups per workflow put back, both query-count tests in `WorkflowListIT` fail (42 and 12 queries instead of 2).
- Browser: clicked through to the last of 41 pages and checked pages 1, 2, 40 and 41; the schedule form still offers all 2,003 workflows.

## 2026-12-28 (M-3: NUL input and AI cost records)

**Done**
- A NUL character in any field the API reads from a request body gets 400 with the field name instead of 500. A model answer with NUL becomes a failed proposal (ADR-037).
- The AI call and its cost are saved in their own transaction, so a proposal that cannot be saved still counts against the daily budget.

**Commands run and results**
- The 22 new tests on the old code → 19 fail. With the fix → all pass.
- `mvn -B verify` with Docker, in two halves → 65 unit + 166 integration tests, 0 failures, 0 skipped.
- Packaged jar against PostgreSQL 16: NUL in a workflow name and in an AI goal → 400 and no `ai_requests` row; `scripts/smoke-test.mjs` → passed.

## 2026-12-28 (M-4: sign-in and database connections)

**Done**
- Sign-in no longer holds a database connection while BCrypt checks the password (ADR-038).

**Measured** (one 4-CPU container, packaged jar, local PostgreSQL 16, pool of 8, worker off, login limit raised for the test; 19 clients signing in without pause for 10 s, two alternating runs of three rounds each; ranges are the round medians)

| | Before | After |
|---|---|---|
| Connections in use | 7 to 8 of 8 | 1 to 2 of 8 |
| Requests waiting for a connection | 11 to 12 | 0 |
| `GET /me` during the sign-ins | 261 to 287 ms | 26 to 53 ms |
| One sign-in | 386 to 433 ms | 416 to 471 ms |

Sign-ins are not faster: the CPU is the limit. They were slightly slower here, probably because the test's other requests, no longer blocked, took more of the CPU.

**Commands run and results**
- `LoginConnectionIT` on the old code: with a pool of 2, only 2 of 6 sign-ins reach the password check → fails. With the fix → all 6, no connection in use, and `/me` still answers.
- `mvn -B verify` with Docker → 65 unit + 169 integration tests, 0 failures, 0 skipped.

## 2026-12-28 (M-5: API-only nodes and Kafka)

**Done**
- With Kafka on, a node with `ORCHESTRIX_WORKER_ENABLED=false` no longer runs tasks or joins the consumer group. It still publishes events (ADR-039).
- `KafkaEventPathIT` ran with the worker off, so it depended on the defect. It now runs as a worker node with the timer jobs mocked, so Kafka is still the only way a task can start there.

**Two real nodes** (packaged jar, one API-only and one worker, PostgreSQL 16, Kafka 3.9.2 with 3 partitions, 20 runs of 2 tasks, 5 s poll)

| | Before | After |
|---|---|---|
| Tasks run by the API-only node | 32 of 40 | 0 of 40 |
| Tasks run by the worker node | 8 | 40 |
| Partitions read by the worker node | 1 or 2 of 3 | 3 of 3 |

This is a small controlled experiment, not a load test. How the 40 tasks were shared before depends on which node Kafka gave which partition.

**Commands run and results**
- `ApiOnlyNodeIT` on the old code → fails. With the fix → passes.
- `mvn -B verify` with Docker → 65 unit + 170 integration tests, 0 failures, 0 skipped.

## 2026-12-28 (M-6: settings in Docker Compose)

**Done**
- The Compose service `app` now gets every setting of the app from `.env` or the shell. Before, all but the database settings and the Flyway locations were ignored without a message (ADR-040).
- Kafka settings are left out on purpose: the Compose broker advertises `localhost:9092`, which the app container cannot reach.
- `ComposeEnvironmentTest` fails when `application.yml` reads a variable that Compose does not pass.

**Same `.env` (Windows line endings), real containers**

| | Before | After |
|---|---|---|
| `ORCHESTRIX_SELF_SERVICE=false`, then sign up | 201 | 403 |
| Own `ORCHESTRIX_JWT_SECRET`, same token after a restart | 401 | 200 |
| Token lifetime, 60 in `.env` and 7 in the shell | 480 min | 7 min |

Without a `.env`, and with a copy of `.env.example`, the app starts with 0 users. A signing key under 32 bytes now stops the container with a clear message.

**Commands run and results**
- `ComposeEnvironmentTest` on the old Compose file → fails. With the fix → passes.
- `node scripts/compose-env-test.mjs` (added after review; real containers, also in CI) → 8 of 8 checks pass. It fails on the old file and when a line is changed to `${NAME}`.
- A name without a value, with Compose 1.29.2, 2.0.1, 2.10.2, 2.20.3, 2.30.3, 2.40.3 and 5.8.1 → `.env` value arrives, shell wins, unset stays absent.
- The script itself needs Compose 2.29.0 or newer: 2.24.7 to 2.28.1 failed it because of how they print the configuration, while the container still got the right values. It passed on every tested version from 2.29.0 to 5.8.1.
- These results show correct behaviour under the tested conditions. They are not proof of production readiness.
- `mvn -B verify` with Docker, in two halves → 68 unit + 170 integration tests, 0 failures, 0 skipped.

## 2026-12-28 (M-7: rate-limit records)

**Done**
- `SlidingWindow` and `LoginThrottle` now remove keys whose times have all expired, at most once per window (ADR-041). Before, every address and email stayed in memory until a restart.
- A successful sign-in no longer leaves an empty record for its address.

**Old and new server** (packaged jar, PostgreSQL 16, sign-in window shortened to 30 s; 500 failed sign-ins and 500 sign-ups, each from its own address)

Each record holds one `ArrayDeque`. Both servers were measured the same way: `jcmd GC.class_histogram`, which counts live objects after a full garbage collection. Each had 588 before any request; the table shows the count above that. One sign-in and one sign-up make 3 records (email, address, address).

| | Before | After |
|---|---|---|
| After one sign-in and one sign-up | 3 | 3 |
| After 500 more of each | 1,503 | 1,503 |
| After 61 s without requests | 1,503 | 1,503 |
| After one more sign-in and sign-up | 1,506 | 3 |
| 7 wrong passwords for one account | 5 × 401, 2 × 429 | 5 × 401, 2 × 429 |

The last 3 belong to the call that cleaned up. An idle server frees nothing: only a call does.

Cleaning 100,000 expired keys took 3.5 ms (median of 9, one machine, no other traffic), which is no promise for a busy server.

**Commands run and results**
- Without the cleanup call, 5 of the first 7 new tests fail. With a cleanup that does not share the lock, `callsAtTheMomentOfACleanupDoNotPassTheLimit` fails.
- `mvn -B verify` with Docker, in two halves → 79 unit + 170 integration tests, 0 failures, 0 skipped. Four of the unit tests were added after review, for a clock that moves back and for the end of the clock's range.
- These results show correct behaviour under the tested conditions. They are not proof of production readiness.

## 2026-12-28 (M-9: all workers on the Operations page)

**Done**
- `/admin/workers/health` also returns every row of the heartbeat table, and the Operations page lists them with alive or not responding (ADR-042). Before, it described only the node that answered. The existing fields are unchanged.

**Old and new server** (packaged jar, PostgreSQL 16, three real processes: one API-only node, worker A with 4 slots, worker B with 2)

| Workers named in the answer of | Before | After |
|---|---|---|
| API-only node | only its own switched-off worker | A and B, alive |
| Worker A | A | A and B, alive |
| Worker B | B | A and B, alive |

After `SIGKILL`, B was shown as not responding 10.3 s later (it can take up to 15 s). After `SIGTERM`, A left the list. With no living worker, the page says so.

**Commands run and results**
- With a query that returns only the node's own row, 3 of the 4 tests in `WorkerNodesIT` fail.
- `mvn -B verify` with Docker, in two halves → 79 unit + 174 integration tests, 0 failures, 0 skipped. Frontend lint and build pass.
- There are no automated browser tests; the page was checked by screenshots of the real nodes.
- After review: operators of every workspace can see all workers. Accepted as an MVP security limitation and documented (threat model, known limitations). A test now fixes the list to four fields without task data.

## 2026-12-28 (N-1: oversized numbers)

**Done**
- `math.arithmetic` refuses numbers with more than 1,000 digits or a scale outside -1000 to 1000 (threat model, row 30). Before, one small workflow could keep every worker busy.

**Evidence, and what it does not cover**
- 87 unit + 175 integration tests, 0 failures, 0 skipped (GitHub checks on `5723110`).
- The attack with 24 tasks was run only on a local server, not against the live demo.
- The live demo got two single inputs, `1E1001` and `1E40000000`. Both failed for good after 1 attempt with `maxAttempts` 3, and a normal run completed afterwards.

## 2026-12-28 (N-2, N-3, N-4, N-7: documentation only)

**Done**
- Documented the limits of the approval rule, the unfixed Kafka defect M-8 and the end of free Spring Boot 3.5 support. Corrected old test counts, the Kafka speed claim and decisions that later ones replaced. No code changed.

**Checked with temporary tests, not committed**

| Approval case | Result |
|---|---|
| Member or admin approves a run they started | 403 |
| Author approves a run an admin started | Allowed |
| Admin, or operator, changes a member's workflow and schedule, then approves the run | Allowed; the run counts as the member's |

| Kafka broker | One publisher try, always inside one open transaction |
|---|---|
| Never reached | 60.0 s, twice |
| Stopped after a successful send | 5.0 s, three times |

With the whole app running and no broker, a two-step run completed in 0.3 s through the poller.

## 2026-12-28 (Flow picture on the run page)

**Done**
- The run page shows every task as a box and every dependency as an arrow, with one sentence for what happens now and one for what comes next (ADR-043). No backend change and no new library.
- Fixed on the same page: it stopped refreshing as soon as a run was cancelled or failed, although a running task still finishes. With one 4-second task and a cancelled run, the old page still said "running" 8 s later; the new one says "succeeded".

**Commands run and results**
- `npm test` (new, Node's own test runner) → 13 passed. One test lays out 200 random workflows of 25 tasks and checks that no boxes overlap, no drawn arrow enters a box and every dependency has exactly one arrow. Arrows can still cross each other in larger workflows; only the two sample shapes are checked to have no crossing.
- `npm run lint`, `npm run build` → pass. `node scripts/smoke-test.mjs` → passed.
- Checked in Chromium against a real backend and PostgreSQL: running, queued, retry, approval, last step, complete, failed, cancelled with a task still running, and a 25-task workflow. The timed-out state is covered only by a unit test.
- On a 390 px phone the page is wider than the screen, as before this change; the flow itself scrolls inside its card.
- After the owner's first review: straight rows, no crossing arrows in the sample shapes, a spinner and stronger color on running tasks, amber for tasks that wait, "Next" in the text always matches the boxes marked "Next", the flow above the approval box, approval settings as a list instead of JSON, the menu on one row at 1280 px, and red only for danger on every page. The seven other pages, sign-in included, were compared before and after. The README screenshots of the other pages still show the old button color.
- Review before merging: the crossing check now follows the drawn Bézier curves (before, it compared only the end points). Its first version missed a symmetric crossing, which its own test caught. Node 22.17.1 cannot run the TypeScript tests and 22.18.0 can, so `package.json` and CI now ask for 22.18 or newer.
- Page width at 390 px, main and this change: the same on every page checked, except a run waiting for approval, which went from 661 px to 500 px. The run, workflow and Operations pages are still wider than the phone because of their tables, as before.
- After merging main (`a0ef23f`): `frontend/test/polling.test.ts` covers the refresh fix. With the old rule (stop as soon as the run is over) it fails. It tests when the page keeps asking and when it stops, not the rendered page, which would need a browser or a DOM library.

## 2026-12-28 (Library updates after the closing audit)

**Done**
- `pom.xml` sets newer versions than Spring Boot 3.5.16 for four libraries: Tomcat 10.1.55 to 10.1.62, Jackson 2.21.4 to 2.21.7, PostgreSQL driver 42.7.11 to 42.7.12, OpenTelemetry 1.49.0 to 1.67.0. No Java code changed.
- Documented the vulnerabilities that remain and the extra query per task when a run is loaded (N-6). Corrected the README (which calls need a workspace, what `SKIP LOCKED` does), the Kafka poll advice in `application.yml` and the test table in `docs/handoff.md`.

**Commands run and results**
- All backend tests, in two parts at the same time → 87 unit + 179 integration tests, 0 failures, 0 skipped. `node scripts/smoke-test.mjs` → 31 of 31.
- Trivy scan of the built jar → 47 reports before, 24 after.
- Request with 7,000 spaces in the `tracestate` header (CVE-2026-118259), local server, median of 40 → 277 ms before, 1.4 ms after.

**Not verified**
- The header was not tried on the live demo. No automated test covers it, and nothing repeats the scan.

## 2026-12-28 (Corrections after the final completion audit)

**Done**
- F-1: validating a version takes the same lock as publishing. Before, a validation that overlapped a publish could write the old status back, although the publish had answered 200.
- F-2, F-3: the 64,000-character limit is checked before a definition is stored (400), and the workflow detail lists versions without their definitions (ADR-044). The page loads the version on screen.
- F-4: two creations with one name at the same moment give 201 and 409 instead of 201 and 500. Only the unique name is translated; other database errors stay errors.
- F-5: documented which numbers `math.arithmetic` cannot keep exactly.

**Commands run and results**
- `WorkflowVersionIT` (new, 10 tests) on the old code → 9 failed. The tenth checks that other database errors are not turned into 409, which was already true. On the new code → 10 passed.
- All backend tests, in two parts at the same time → 87 unit + 189 integration tests, 0 failures, 0 skipped. `npm run lint`, `npm test` (13), `npm run build` → pass. `node scripts/smoke-test.mjs` → passed.
- Local server: validate and publish at the same moment, 150 times → 0 publishes lost (126 before). 80 creations in groups of four with one name → 20 times 201, 60 times 409.
- 256 MB heap, 240 stored versions of 250 KB, 20 detail requests at once → all 200 with 35 KB each, no memory error.
- Workflow page checked in Chromium: switching, editing, saving, validating and publishing versions, and the message for a definition that is too large. There is no automated browser test.

## 2026-12-28 (GitHub presentation)

**Done**
- Documentation and images only, no application code. The README and the architecture page now say what was run as one process, as several processes on one machine, and what was never tested (several machines, load balancer, PostgreSQL failover).
- Corrected the README: progress of a run is kept, not every run; who can approve; the API rows changed by #29; the outbox publisher in the diagram; the date of the measurements; what was tested only against stand-ins.
- Added the MIT License after a check of the libraries, the bundled files and the frontend packages. The license notices of the code inside the web page (React and others) are served at `/assets/third-party-notices.txt`.
- Removed private preparation notes from `docs/`. New screenshots of the workflow, AI proposals, schedules and Grafana pages from the current version.

**Commands run and results**
- Local server with the sample workflows, Prometheus and Grafana, 5.5 minutes: 103 runs started, 83 approvals, no `ERROR` in the log.
- Links between the Markdown files checked with a script → none broken.

## 2026-12-28 (Documentation corrections after the architecture check)

**Done**
- Documentation only; no code, migration, dependency, configuration, Docker or CI change. The code freeze stays in effect. A read-only check of the source at `87437c7` had found statements that were too strong or wrong.
- Corrected: only the latest overruling retrier is blocked from approving; the claim sets RUNNING in SQL; the run lock is `FOR NO KEY UPDATE`; not every row change has its own audit and outbox row; a result can be lost while PostgreSQL is down; an unsafe tool can still ask for a retry; the lease counter counts leases found; the architecture diagram and module table; which clock sets and checks each time.
- The Compose Kafka broker is published on the computer's network interfaces and has no authentication. The README had said that it is reachable only from the local machine.
- Added the decisions on the seven critical scan findings, and what was not checked.

**Commands run and results**
- From a scratch copy of `87437c7`, with SQL logging on: the locks on runs, workflows, schedule edits and workspaces were sent as `for no key update`, firing a schedule as `FOR UPDATE SKIP LOCKED`.
- A throwaway test in that copy, not committed: after a second operator retried, the first retrier could approve; after the only rejecter retried, the stored retrier was cleared; the starter stayed blocked; cancelling a run closed its pending approval without a record of its own.
- The full test suite was not run by hand for this change.

## 2026-12-29 (P2-01: stopping a run while its tasks are being claimed)

**Done**
- Cancel, permanent failure, rejection, approval expiry, run timeout and lease recovery lock the waiting tasks before they cancel them (ADR-045). No migration, dependency, configuration or API change.
- `StopWhileClaimingIT` (new, 23 tests). It keeps a transaction open, waits until PostgreSQL reports that the other one is blocked by it, and then lets it commit, so the race happens in every run of the test.

**Commands run and results**
- `StopWhileClaimingIT` on the old code: 9 of 23 failed, among them all six ways to stop a run. The other 14 cover behaviour that had to stay the same. On the new code: 23 passed, and again in 8 repetitions with two at a time.
- Two wrong versions on purpose: the run locked with `FOR UPDATE` gave deadlocks and 3 failed tests; locking RUNNING tasks as well gave 1 failed test (the lease renewal had to wait).
- All backend tests, in two parts at the same time: 87 unit + 212 integration tests, 0 failures, 0 skipped. `npm run lint`, `npm test` (13), `npm run build`: pass.
- The same HTTP script against the old and the new build: first cancel refused in 99 of 100 rounds before and 0 of 100 after (1 worker, 25 short tasks); a permanent failure lost in 44 of 60 rounds before and 0 of 60 after. 0 deadlocks.
- Speed without cancels, 100 runs of 25 tasks, 4 repetitions, each build measured twice in turn: 160 to 191 tasks per second before, 161 to 193 after.

## 2026-12-29 (P3-03 and P3-04: ports and default passwords of Docker Compose)

**Done**
- Compose publishes every port on `127.0.0.1` only: PostgreSQL, Kafka, the app, Prometheus, Grafana and Jaeger. The database password has no default, and Grafana has no accounts (ADR-047). No migration, dependency or API change. Kafka's listener settings did not change.
- The crash demo reads the password from `.env` when the shell does not have it. CI uses its own throwaway password.

**Commands run and results** (Linux, Docker Engine 29.10.2; Docker Desktop on Windows was not tested)
- From a container on another Docker network, through the computer's own address: before, a sign-in as superuser with the public password and an answer from the broker; after, both connections refused. The same for the app, Prometheus, Grafana and both Jaeger ports: all answered before, and `admin` with the public password had full Grafana admin rights; after, all refused.
- Grafana on the computer itself: the dashboard is found, a query returns data, there are 0 users, and signing in with `admin` and either `admin` or the old password is refused.
- Old volume with a new password in `.env`: the backend stops with `password authentication failed`. After `\password` it accepts only the new one, and the data is still there.
- New volume, backend on the host with Kafka on: `scripts/smoke-test.mjs` passed, 21 of 21 outbox events published, consumer lag 0. App in a container: smoke test passed, traces arrived in Jaeger. Prometheus on Linux then needs the target `app:8080`; with it, and with a backend on the host and the normal target, the scrape worked. `scripts/crash-demo.mjs --auto`: passed.
- `scripts/compose-env-test.mjs`: passed, with new checks for the ports and the missing password. The same rules, and the one for Grafana, are in `ComposeEnvironmentTest` (3 new tests), which needs no Docker.
- All backend tests, in two parts at the same time: 93 unit + 221 integration tests, 1 failure (before the Grafana test was added, which makes 94). `ThreatModelIT` compared its output with the configured password, which was now empty. The tests now configure a distinctive one, and the check covers four outputs instead of one. `ThreatModelIT` then passed.

## 2026-12-29 (P3-06: parallel AI calls over the daily budget)

**Done**
- Every AI call is reserved at its highest price before it starts and settled afterwards, under a lock on the workspace row (`AiBudget`, ADR-048). V12 allows the status PENDING. No new dependency, setting or service.
- A call that may have been billed keeps its highest price: refusals, interrupted requests and unreadable answers counted as 0 before. An interrupted request now also cancels its call.
- `AiBudgetIT` (22 tests), `AiBudgetOffIT` (1) and one test each in `SeededDatabaseUpgradeIT` and `AnthropicAiGatewayTest`.

**Commands run and results** (stub providers only, no real AI call)
- Old code, budget 0.15 with 0.03 spent, calls of 0.12 held together by a barrier: 2 of 2 and 5 of 5 accepted, 0.27 and 0.63 in total, 10 of 10 repeats.
- All backend tests, in two parts at the same time: 95 unit + 245 integration tests, 0 failures, 0 skipped. `npm run lint`, `npm test` (13), `npm run build`: pass.
- The lock removed on purpose: 3 of the 22 tests in `AiBudgetIT` failed, in each of 4 runs.
- One of the new tests failed in 1 of 3 extra repeats, because its three threads blocked each other while checking for locks. It now checks once; 5 repeats passed.
- Two servers on one database, 10 calls at once, budget 0.30: 3 accepted, 7 refused, 0.26 reserved. One server killed with `kill -9` during a call: after its restart the reservation was still there and counted.
- The version before this change on the new schema: starts with the default settings, but not with the demo accounts configured, unless Flyway is told to ignore missing migrations (runbook).
- Interrupting a call to a local server that never answers: on a virtual thread, which the application uses, the connection closed within 10 ms and there was no second try. On a platform thread it stayed open until the timeout.

**After an independent review of the change**
- The SDK's automatic retries are off (`maxRetries(0)`, before 1). After a lost connection, a second try that got a 429, a 5xx or a 401 made the call count as 0, although the first try may have been billed. The architecture document now describes reserve, call, settle and save (ADR-048).
- `AnthropicNoRetryIT` (3 tests) counts the complete HTTP requests that reach a local server. With one retry switched back on, all 3 fail on the number of requests (2, 3 and 2 instead of 1, 2 and 1); without it they pass.
- All backend tests, in two parts at the same time: 95 unit + 248 integration tests, 0 failures, 0 skipped.
- Found on the way and not changed: OkHttp, the HTTP client below the SDK, sends a request again after a redirect or a 503 with `Retry-After: 0`. The first attempt then ended with an answer from the provider, so no lost connection is hidden.

## 2026-12-29 (P3-08: an emoji at the point where text is cut)

**Done**
- `notify.mock` shortened its preview with `substring(0, 500)`. With an emoji on characters 500 and 501 this kept half of it, PostgreSQL refused the output, and the task stayed RUNNING until lease recovery ended it as OUTCOME_UNKNOWN.
- `TextLimit.shorten` cuts one char earlier in that case. It replaces the same cut in four more places, where the save worked but the text ended in a question mark: task error message, failure reason of a run, name suggested by the model, and the goal inside the built-in model's proposal. No migration, dependency or setting.
- `TextLimitTest` (10 cases) and `EmojiAtTextLimitIT` (7 cases, real PostgreSQL).

**Commands run and results**
- Old code: 5 of the 7 cases in `EmojiAtTextLimitIT` fail, one with `invalid input syntax for type json`. The other two are an emoji that fits and one that starts after the cut.
- All backend tests: 105 unit + 255 integration tests, 0 failures, 0 skipped.

**Not changed**
- `WorkflowSchedule.failed` (1000 chars) and the audit values in `ToolDefinition` (200 chars) use the same kind of cut. No text a user can write reaches them today: the first gets short fixed messages, the second fixed choices, allowed recipients and ids.
- An emoji built from several characters, such as a family, can still be shortened to its first part. That is valid text and is saved.

## 2026-12-30 (cleanup after the reviews of P3-06 and P3-08)

**Done**
- ADR-048 documents the SDK's 401 resend for Anthropic profiles and workload identity federation, but not static API-key or authentication-token credentials. It also no longer says that such attempts hide nothing.
- `AnthropicNoRetryIT` no longer depends on the test order: the 429 answer of its local server closes the connection, so the next test cannot reuse it.
- `EmojiAtTextLimitIT` reads the shortened goal back from PostgreSQL. A comment and a test name of `TextLimit` now say "surrogate pair" instead of "character".

**Commands run and results**
- `AnthropicNoRetryIT` in all 6 orders: before, 2 failed, and in 2 others the test of a new connection used an old one; now all pass, each with a new connection. With one SDK retry switched back on, all 3 tests fail (2 orders tried).
- The old cut put back for the goal: only the changed test in `EmojiAtTextLimitIT` fails.
- All backend tests, in two parts at the same time: 105 unit + 255 integration tests, 0 failures, 0 skipped.

**Not changed**
- No executable production code. The compiled `TextLimit` class is identical. The 401 case was read in the SDK's source, not run.

## 2026-12-30 (final iteration 1: the HTTP client no longer repeats an AI request)

**Done**
- Found while preparing the real AI test: OkHttp, below the Anthropic SDK, repeats the POST after a 307, a 308 or a 503 with `Retry-After: 0`. One AI call became up to 21 requests against a local server, and `ai_requests` recorded one. `SendOnceBody` stops this (ADR-049).
- The proposals page always called the provider "a deterministic fake", also with the Anthropic adapter switched on. The text is now true for both.

**Commands run and results**
- `AnthropicNoRetryIT`: with the old code its 4 new cases fail. With only one of the two parts of the correction removed, it fails as well.
- All backend tests, in parts: 105 unit + 275 integration tests, 0 failures, 0 skipped. Frontend: lint, 13 tests, two builds with identical files. After that run, only comments, documents and one test helper changed; the Anthropic tests (18) ran again.

**Not tested**
- The real Anthropic API. The 401 resend was read in the SDK's source, not run.

## 2026-12-30 (final iteration 2: Spring Boot 4.2.1)

**Done**
- Spring Boot 3.5.16 to 4.2.1, still with Jackson 2 (ADR-050). In the application's Java files only a comment changed; 20 test files have new imports or names. The four version overrides for Spring Boot 3.5 are gone.
- Kafka client 4.4.0 and the optional broker 4.4.0; `lz4-java` 1.11.4 and `snappy-java` 1.1.10.9.

**Commands run and results**
- All backend tests, in parts: 105 unit + 275 integration tests, 0 failures, 0 skipped.
- The same database with the old version, then the new one, then the old one again: it started each time and `scripts/smoke-test.mjs` passed each time.
- The answers of 14 API requests from both versions compared: the only differences are the fields `type` and `instance` in error answers, and the order of fields.
- With the Compose broker and Kafka on: smoke test passed, 21 of 21 events published.
- Trivy 0.77.0 on the JAR: 24 reports before, 0 after.

**Not tested**
- The upgrade on the hosted demo and its Neon database.

## 2026-12-30 (final iteration 2: scanning and operations)

**Done**
- New workflow `Security scan`: application, frontend and secrets fail the check, the Java base image is only reported. It runs on pull requests and every Monday. Both workflows now have read-only access to the repository.
- Load test repeated on the old and the new version, in turns ([results](docs/load-test.md#again-on-spring-boot-421)).
- Steps to go back to an older deployment; known limitations now say that there are no alerts.

**Commands run and results**
- The three failing checks of the scan, run locally: they pass on the current code. The application check fails on the old JAR, and the secrets check fails on a planted fake key, also in a document or a test.

**Not tested**
- The Monday run, and a rollback on Render.

## 2026-12-30 (last round: reliability)

**Done**
- Targets written down first ([operations-targets.md](docs/operations-targets.md)), ten alert rules with tests, a runbook entry for each.
- `scripts/reliability-test.mjs` (load with planned failures, and updates under load) and `scripts/restore-test.sh`.
- Corrected: a schedule that never moved on, missing limits per workspace, no Content-Security-Policy, 500 instead of 409 for database conflicts, AI calls on a closed connection (ADR-051), and an alert that missed errors after an outage.

**Commands run and results**
- `mvn verify`: 115 unit + 281 integration tests, 0 failures, 0 skipped. `promtool test rules`: success.
- Two hours with four planned failures: 40,442 runs, all completed. Five of seven targets met, T1 missed, T2 met for server errors but not proven for requests without an answer. All numbers: [reliability-report.md](docs/reliability-report.md).
- 12 more minutes with the same faults and the final code: the corrected alert fired, every request got an answer, 4,047 runs completed.
- Backup, deletion and restore of 473 MB while runs were active: 22.2 s, 18 of 18 tables equal.
- Update from `v0.1.0`, back, and again, under load: 3,618 runs, all completed.
- All pages in a real browser (Chromium) with the new Content-Security-Policy: no violation. An injected script and a request to another site were blocked.

**Not tested**
- Several machines, failover of PostgreSQL, the real AI service, failures of the real email service, more than two hours.

## 2026-12-31 (approvals, sessions, browser tests, two API containers)

**Done**
- The author and the publisher of a version, the last person who changed the schedule, and everyone who overruled a rejection can no longer approve the run (ADR-053). This replaces the choice of 28 December to only document these gaps.
- Signing out, a new password and a disabled account end the token on the server (ADR-052).
- Browser tests with Playwright in CI, which also check that no page breaks the Content-Security-Policy.
- A setup with two API and two worker containers behind nginx, with shared PostgreSQL and Kafka, and a test for it in CI (ADR-054). The test found that nginx waited too long for a dead container.
- After an independent review: open runs from before the update also get their list of people who may not approve; a late answer for the old account no longer ends a new session; an outage while the page loads no longer signs the user out; the demo link "Continue as" is hidden when the other account would be refused as well.

**Commands run and results**
- `mvn verify`: 116 unit + 296 integration tests, 0 failures, 0 skipped. Frontend: lint, 14 tests and build. `npm run e2e`: 7 passed.
- `node scripts/multi-instance-test.mjs --kafka`: passed, 334 runs under load, all stored once and completed. While one API container was killed and later the other one stopped, 2 starts got a 504 and worked when repeated ([results](docs/multi-instance-test.md)).
- `v0.1.0` to this version, back, and again, under load (schema 11 to 13): 3,266 runs, all completed, no attempt recorded twice. The one API process was away for 10 to 12 s each time (712 of 3,956 requests got no answer, clients repeated them), and everybody had to sign in again after the change to this version.

**Not tested**
- Several machines, failover of PostgreSQL or Kafka.

## 2026-12-31 (shorter README)

**Done**
- README cut from about 390 to about 150 lines: one architecture diagram, results with the missed target, a short start with Docker, and what Kafka is for with the measured numbers.
- Nothing was thrown away: the details moved to `docs/setup.md`, `docs/features.md` and the endpoint table to `docs/api-examples.md`.

**Checked**
- All links and anchors, the diagram in a browser, and the short start with Docker Compose. No application code changed.
