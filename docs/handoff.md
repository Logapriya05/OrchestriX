# Handoff (MVP + Phase 2)

## 1. Summary
The MVP and Phase 2 are implemented and tested. State of this page: 28 December 2026.

- **Core:** JWT auth with workspace roles, immutable workflow versions, one DAG validator for manual and AI-proposed workflows,
  and a PostgreSQL-backed engine with atomic claims, leases, lease recovery, bounded retries, cancel and operator retry.
- **Around it:** parallel worker slots and lease renewal (ADR-019), cron schedules (ADR-020), run timeout and approval expiry
  (ADR-017), limits per workspace (ADR-026), retention (ADR-028), sign-up and members (ADR-029), and a React UI.
- **Approvals:** the person who started a run cannot approve it. This is a limited separation-of-duties control
  ([limits](known-limitations.md#the-approval-rule-is-a-limited-control)).
- **Off by default:** Kafka events (ADR-013), the Anthropic adapter (ADR-014) and real email through Resend (ADR-021). The last two
  were tested only against local stand-ins.
- **Operations:** Prometheus metrics, tracing checked with a real Jaeger (ADR-031), an optional Grafana dashboard.
- **Not added:** RAG (ADR-016).

## 2. Start and stop
```bash
docker compose up -d db
cd backend && ./mvnw spring-boot:run        # :8080   (Windows: mvnw.cmd spring-boot:run)
cd frontend && npm install && npm run dev   # :5173
# stop: Ctrl+C both, then
docker compose stop db
```

## 3. Build and test commands (GitHub checks on commit `dd6bb93`, 2026-12-28)
| Command | Result |
|---|---|
| `./mvnw -B verify` (needs Docker) | 87 unit + 189 integration tests, 0 failures, 0 skipped, counted after ADR-044 (`./mvnw -B test` runs only the unit tests) |
| `npm run lint` / `npm test` / `npm run build` | passed, 13 tests. There are no browser tests |
| `node scripts/smoke-test.mjs` against the demo image, limited to 512 MB | 31 of 31 checks passed |
| `node scripts/crash-demo.mjs --auto` | passed |

## 4. APIs
See the table in README.md and full examples in api-examples.md.

## 5. Tables / migrations
V1 users, workspaces, workspace_members · V2 workflow_definitions, workflow_versions ·
V3 workflow_executions, task_executions, task_dependencies, approval_requests, audit_events,
outbox_events · V4 ai_requests, workflow_proposals · V5 inbox_events · V6 run deadline and approval expiry · V7 workflow_schedules · V8 email_deliveries · V9 claim order index · V10 outbox failures and retention indexes · V11 run traces, worker nodes, overruled rejections ·
seed V100 demo users (opt-in, ADR-035) · demo V101 sample workflows (`demo` profile only).

## 6. Environment variables
See `.env.example` (all safe local values): `ORCHESTRIX_DB_URL/USER/PASSWORD/POOL_SIZE`,
`ORCHESTRIX_SERVER_PORT`, `ORCHESTRIX_FLYWAY_LOCATIONS`, `ORCHESTRIX_JWT_SECRET` (≥ 32 chars),
`ORCHESTRIX_TOKEN_TTL_MINUTES`, `ORCHESTRIX_WORKER_ENABLED/POLL_MS/LEASE_MS/CONCURRENCY/SHUTDOWN_GRACE_MS`,
`ORCHESTRIX_SCHEDULE_POLL_MS`, `ORCHESTRIX_SCHEDULES_PER_WORKSPACE`,
`ORCHESTRIX_LEASE_RECOVERY_MS`, `ORCHESTRIX_RETRY_BASE_MS/MAX_MS`, `ORCHESTRIX_EXECUTION_TIMEOUT`, `ORCHESTRIX_APPROVAL_TIMEOUT`, `ORCHESTRIX_SELF_SERVICE`, `ORCHESTRIX_WORKFLOW_CHANGES_PER_MIN`, `ORCHESTRIX_RUNS_PER_MIN`, `ORCHESTRIX_RETENTION_RUNS/EVENTS`, `ORCHESTRIX_AI_DAILY_BUDGET_USD`, `ORCHESTRIX_AI_PROVIDER/TIMEOUT_MS/RATE_LIMIT_PER_MIN`, `ORCHESTRIX_ANTHROPIC_*` (model, max output tokens,
effort, fallbacks, prices; the key itself is `ANTHROPIC_API_KEY` in the shell only),
`ORCHESTRIX_KAFKA_ENABLED`, `ORCHESTRIX_KAFKA_BOOTSTRAP`, `ORCHESTRIX_KAFKA_TOPIC`, `ORCHESTRIX_OUTBOX_PUBLISH_MS`.

Email step: `ORCHESTRIX_EMAIL_ENABLED`, `ORCHESTRIX_EMAIL_FROM`, `ORCHESTRIX_EMAIL_ALLOWED_RECIPIENTS`; the key is `RESEND_API_KEY` in the shell only.

Hosted demo: `SPRING_PROFILES_ACTIVE=demo` and `PORT` (docs/deployment.md).

## 7. Not done yet
Per-workflow time limits; email verification and password reset; token revocation; real-model evaluation scores; a test against the
real Resend service; the upgrade from Spring Boot 3.5, which has no free support any more; the fix for the Kafka publisher that
holds a database connection (M-8). Full list: [known-limitations.md](known-limitations.md).

## 8. Code walkthrough (read in this order)
1. `workflow/spec/WorkflowValidator` – every rule a workflow must pass; Kahn's algorithm for cycles and depth.
2. `execution/domain/TaskStatus` and `TaskExecution` – the state machine and the only methods that change status.
3. `execution/engine/ExecutionEngine` – start, advance (scheduler), completeTask (fencing), recoverExpiredLease, expireApproval, timeOutExecution, approve, cancel, retry, failExecution. Read the class comment on locking first.
4. `execution/engine/TaskClaimer` – the one-statement atomic claim.
5. `execution/engine/WorkerPool` and `TaskWorker` – slots, then claim → run tool outside a transaction → complete; permission re-check and timeouts.
   `schedule/ScheduleFirer` – one transaction per cron fire time.
6. `identity/security/WorkspaceContextResolver` + `WorkspaceAccessService` – how every request gets a verified workspace and role.
7. `ai/proposal/ProposalService` – model output treated as untrusted input; why accept creates only a draft.
8. Tests: `it/ExecutionEngineIT` reads as a list of the system's guarantees.

## 9. Interview questions
**Q1. How do you stop two workers from running the same task?**
One UPDATE claims the task: a CTE selects a READY row `FOR UPDATE SKIP LOCKED`, and the UPDATE sets RUNNING with `lease_owner`, `lease_expires_at` and `attempt_count + 1`. Row locks make the selection exclusive; SKIP LOCKED lets other workers take other rows instead of waiting. The extra `WHERE status IN ('READY','RETRY_WAIT')` in the UPDATE is a second guard. The concurrency test runs 6 threads against 20 tasks and asserts 20 distinct claims.

**Q2. A worker crashes after claiming a task. What happens?**
The task stays RUNNING with a lease that expires (30 s). `LeaseRecoveryJob` finds it, locks the execution, and moves it to RETRY_WAIT (or TIMED_OUT if attempts are used up). If the tool is not safe to repeat, the task fails with `OUTCOME_UNKNOWN` instead and a person decides. If the "crashed" worker was only slow and reports later, `completeTask` sees the lease owner/attempt no longer match and discards the result (`STALE_RESULT_DISCARDED`). This is at-least-once execution for idempotent tools. Every tool also receives an idempotency key (`executionId:taskKey`).

**Q3. Why lock the execution row when completing a task?**
Two prerequisites of task C can finish at the same time on two workers. Under READ COMMITTED each transaction might not see the other's SUCCEEDED row and neither would unblock C, so the run hangs. Taking `SELECT … FOR UPDATE` on the execution serializes state changes per execution, so the second transaction sees the first one's commit. Different executions still proceed in parallel.

**Q4. How do you make sure the AI cannot run something dangerous?**
The model only returns text. It is parsed strictly (unknown fields rejected), then validated by the same `WorkflowValidator` as manual workflows: task types must be in the compiled-in allowlist (there is no shell/HTTP-URL/SQL tool), parameters must match each tool's schema, the DAG must be acyclic and bounded, and the user's role must allow each tool. A valid proposal only becomes a DRAFT workflow; a human must publish and run it, and tools like `notify.mock` additionally require approval at run time.

**Q5. Why is a workflow version immutable, and how is that enforced?**
So that an execution's behaviour is fixed at the moment it starts and is auditable. `definition_json` is mapped `updatable = false`, edits create version n+1, executions store `workflow_version_id`, and a partial unique index allows only one PUBLISHED version per workflow. `executionKeepsItsVersionWhenANewVersionIsPublished` tests it.

**Q6. Two nodes see the same due cron schedule. Why is there only one run?**
Each node claims the schedule row with `FOR UPDATE SKIP LOCKED` and re-checks `next_fire_at <= now`. The run and the new `next_fire_at` commit together, so the second node either skips the locked row or finds it no longer due. A unique index on `(schedule_id, scheduled_for)` would refuse a duplicate even if that logic had a bug.

**Q7. A tool runs longer than its lease. Does another worker take the task?**
No. The worker renews the lease every third of its duration while it waits for the tool. A crashed process stops renewing, so the lease can stay short. If renewal finds that another worker owns the task, the tool is interrupted and its result is discarded by the same fencing check as in Q2.

More questions, on approvals, unsafe steps, limits, events, retention and members: [study-notes.md](study-notes.md).

## 10. Acceptance smoke test
**Passed, 31 of 31 checks**, in the GitHub checks on commit `dd6bb93` (2026-12-28), against the demo image. The script covers a manual workflow
from validation to a finished run, retry, the approval gate, data flow, the timeline, rejection of cyclic and unknown-tool workflows,
workspace isolation and the AI proposal boundary.
