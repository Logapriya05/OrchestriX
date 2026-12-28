# Handoff (MVP + Phase 2)

## 1. Summary
All three MVP work packages are implemented and tested: JWT auth with workspace roles, immutable
workflow versions, a DAG validator shared by manual and AI-proposed workflows, a PostgreSQL-backed
worker with atomic SKIP LOCKED claims, leases, lease recovery, bounded retries with jitter,
approval gates, cooperative cancel, operator retry, a per-transition audit + outbox trail, a
fake-provider AI gateway with proposal review, and a React UI for all of it. Phase 2 so far adds
Testcontainers and an optional Kafka path (outbox publisher, consumer, inbox dedup). It also adds an
optional Anthropic adapter behind the AI gateway, with a per-workspace rate limit and cost tracking, a
Resilience4j circuit breaker on AI calls, Prometheus metrics, tracing hooks and an optional
Grafana dashboard, a request size cap and a threat-model test suite
(docs/threat-model.md). RAG was considered and not added (ADR-016).
Login throttling and an AI proposal evaluation set (ProposalEvalIT) were added on 2026-12-22, and so were an overall run timeout and approval expiry (ADR-017). Parallel worker slots, lease renewal (ADR-019) and cron schedules (ADR-020) followed on 2026-12-22.

## 2. Start and stop
```bash
docker compose up -d db
cd backend && ./mvnw spring-boot:run        # :8080   (Windows: mvnw.cmd spring-boot:run)
cd frontend && npm install && npm run dev   # :5173
# stop: Ctrl+C both, then
docker compose stop db
```

## 3. Build and test commands (actual results, 2026-12-21)
| Command | Result |
|---|---|
| `./mvnw -B test` | 27 tests, 0 failures |
| `./mvnw -B verify` (Docker running) | 41 unit + 56 integration tests, 0 failures, BUILD SUCCESS (Testcontainers: PostgreSQL 16, Kafka 3.9.2) |
| `npm run lint` / `npm run build` | clean / built |
| `node scripts/smoke-test.mjs` | 26/26 checks PASS |

## 4. APIs
See the table in README.md and full examples in api-examples.md.

## 5. Tables / migrations
V1 users, workspaces, workspace_members · V2 workflow_definitions, workflow_versions ·
V3 workflow_executions, task_executions, task_dependencies, approval_requests, audit_events,
outbox_events · V4 ai_requests, workflow_proposals · V5 inbox_events · V6 run deadline and approval expiry · V7 workflow_schedules · V8 email_deliveries · V9 claim order index · V10 outbox failures and retention indexes · seed V100 demo users (opt-in, ADR-035).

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
Per-workflow time limits; email verification and password reset; token revocation; real-model evaluation scores;
span export tested against a real collector. Full list: known-limitations.md.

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
**Passed.** `node scripts/smoke-test.mjs` ran against the live app on 2026-12-21: manual workflow → validate → publish → execute (idempotent) → dependency scheduling → retry → approval gate → task results and data flow → timeline order, plus cyclic and unknown-tool rejection, workspace isolation, and the AI proposal boundary: 26/26 PASS.
