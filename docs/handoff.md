# Handoff (MVP + Phase 2)

## 1. Summary
The MVP and Phase 2 are implemented and tested. State of this page: 30 December 2026.

- **Core:** JWT auth with workspace roles, immutable workflow versions, one DAG validator for manual and AI-proposed workflows,
  and a PostgreSQL-backed engine with atomic claims, leases, lease recovery, bounded retries, cancel and operator retry.
- **Around it:** parallel worker slots and lease renewal (ADR-019), cron schedules (ADR-020), run timeout and approval expiry
  (ADR-017), limits per workspace (ADR-026), retention (ADR-028), sign-up and members (ADR-029), and a React UI.
- **Approvals:** nobody can approve a run they started, wrote, published, scheduled or retried after a rejection (ADR-053). This is a limited approval control
  ([limits](known-limitations.md#the-approval-rule-is-a-limited-control)).
- **Off by default:** Kafka events (ADR-013), the Anthropic adapter (ADR-014) and real email through Resend (ADR-021). The Anthropic
  adapter was tested only against local stand-ins. One real email was sent and received on 30 December 2026.
- **Operations:** Prometheus metrics, ten tested alert rules ([runbook](runbook.md#when-an-alert-fires)), tracing checked with a real Jaeger (ADR-031), an optional Grafana dashboard.
- **Not added:** RAG (ADR-016).

## 2. Start and stop
Needs `ORCHESTRIX_DB_PASSWORD` in `.env` and in the shell of the backend ([README](../README.md#run-it-locally)).
```bash
docker compose up -d db
cd backend && ./mvnw spring-boot:run        # :8080   (Windows: mvnw.cmd spring-boot:run)
cd frontend && npm install && npm run dev   # :5173
# stop: Ctrl+C both, then
docker compose stop db
```

## 3. Build and test commands (2026-12-30, Spring Boot 4.2.1)
| Command | Result |
|---|---|
| `./mvnw -B verify` (needs Docker) | 116 unit + 296 integration tests, 0 failures, 0 skipped (`./mvnw -B test` runs only the unit tests) |
| `npm run lint` / `npm test` / `npm run build` | passed, 14 tests. `npm run e2e` against the running demo image: 7 browser tests passed |
| `node scripts/smoke-test.mjs` against the demo image, limited to 512 MB | 31 of 31 checks passed |
| `node scripts/crash-demo.mjs --auto` | passed |

## 4. APIs
See the table in README.md and full examples in api-examples.md.

## 5. Tables / migrations
V1 users, workspaces, workspace_members · V2 workflow_definitions, workflow_versions ·
V3 workflow_executions, task_executions, task_dependencies, approval_requests, audit_events,
outbox_events · V4 ai_requests, workflow_proposals · V5 inbox_events · V6 run deadline and approval expiry · V7 workflow_schedules · V8 email_deliveries · V9 claim order index · V10 outbox failures and retention indexes · V11 run traces, worker nodes, overruled rejections · V12 PENDING AI calls · V13 sessions, approval exclusions, publisher and last schedule editor ·
seed V100 demo users (opt-in, ADR-035) · demo V101 sample workflows (`demo` profile only).

## 6. Environment variables
See `.env.example` (local values; `ORCHESTRIX_DB_PASSWORD` has no default and must be set): `ORCHESTRIX_DB_URL/USER/PASSWORD/POOL_SIZE`,
`ORCHESTRIX_SERVER_PORT`, `ORCHESTRIX_FLYWAY_LOCATIONS`, `ORCHESTRIX_JWT_SECRET` (≥ 32 chars),
`ORCHESTRIX_TOKEN_TTL_MINUTES`, `ORCHESTRIX_WORKER_ENABLED/POLL_MS/LEASE_MS/CONCURRENCY/SHUTDOWN_GRACE_MS`,
`ORCHESTRIX_SCHEDULE_POLL_MS`, `ORCHESTRIX_SCHEDULES_PER_WORKSPACE`,
`ORCHESTRIX_LEASE_RECOVERY_MS`, `ORCHESTRIX_RETRY_BASE_MS/MAX_MS`, `ORCHESTRIX_EXECUTION_TIMEOUT`, `ORCHESTRIX_APPROVAL_TIMEOUT`, `ORCHESTRIX_SELF_SERVICE`, `ORCHESTRIX_WORKFLOW_CHANGES_PER_MIN`, `ORCHESTRIX_RUNS_PER_MIN`, `ORCHESTRIX_RETENTION_RUNS/EVENTS`, `ORCHESTRIX_AI_DAILY_BUDGET_USD`, `ORCHESTRIX_AI_PROVIDER/TIMEOUT_MS/RATE_LIMIT_PER_MIN`, `ORCHESTRIX_ANTHROPIC_*` (model, max output tokens,
effort, fallbacks, prices; the key itself is `ANTHROPIC_API_KEY` in the shell only),
`ORCHESTRIX_KAFKA_ENABLED`, `ORCHESTRIX_KAFKA_BOOTSTRAP`, `ORCHESTRIX_KAFKA_TOPIC`, `ORCHESTRIX_OUTBOX_PUBLISH_MS`.

Email step: `ORCHESTRIX_EMAIL_ENABLED`, `ORCHESTRIX_EMAIL_FROM`, `ORCHESTRIX_EMAIL_ALLOWED_RECIPIENTS`; the key is `RESEND_API_KEY` in the shell only.

Hosted demo: `SPRING_PROFILES_ACTIVE=demo` and `PORT` (docs/deployment.md).

## 7. Not done yet
Per-workflow time limits; email verification and password reset; any request to the real Anthropic service, and evaluation
scores for a real model; the move from Jackson 2 to Jackson 3 (ADR-050); the fix for the Kafka publisher that
holds a database connection (M-8). Full list: [known-limitations.md](known-limitations.md).

## 8. Code walkthrough (read in this order)
1. `workflow/spec/WorkflowValidator` – every rule a workflow must pass; Kahn's algorithm for cycles and depth.
2. `execution/domain/TaskStatus` and `TaskExecution` – the state machine and the methods that change status. The one exception is the claim (step 4).
3. `execution/engine/ExecutionEngine` – start, advance (scheduler), completeTask (fencing), recoverExpiredLease, expireApproval, timeOutExecution, approve, cancel, retry, failExecution. Read the class comment on locking first.
4. `execution/engine/TaskClaimer` – the one-statement atomic claim, which sets RUNNING in SQL.
5. `execution/engine/WorkerPool` and `TaskWorker` – slots, then claim → run tool outside a transaction → complete; permission re-check and timeouts.
   `schedule/ScheduleFirer` – one transaction per cron fire time.
6. `identity/security/WorkspaceContextResolver` + `WorkspaceAccessService` – how every request gets a verified workspace and role.
7. `ai/proposal/ProposalService` – model output treated as untrusted input; why accept creates only a draft.
8. Tests: `it/ExecutionEngineIT` reads as a list of the system's guarantees.

## 9. Acceptance smoke test
**Passed, 31 of 31 checks**, in the GitHub checks on commit `2a7f171` (2026-12-28), against the demo image. The script covers a manual workflow
from validation to a finished run, retry, the approval gate, data flow, the timeline, rejection of cyclic and unknown-tool workflows,
workspace isolation and the AI proposal boundary.
