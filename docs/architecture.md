# Architecture

## Components

```
┌──────────── Browser ────────────┐
│ React + TS (Vite dev server)    │  /api proxied to :8080
└───────────────┬─────────────────┘
                │ JSON + Bearer JWT + X-Workspace-Id
┌───────────────▼──────────────────────────────────────────────────────────┐
│ Spring Boot (one JVM)                                                     │
│                                                                           │
│  identity   SecurityConfig (JWT), AuthController, WorkspaceAccessService, │
│             @CurrentWorkspace resolver -> WorkspaceContext                │
│  workflow   WorkflowController -> WorkflowService                         │
│             spec/: WorkflowSpecParser (strict JSON), WorkflowValidator    │
│  execution  ExecutionController, ApprovalController, AdminController      │
│             ExecutionService (facade, DTOs, lock-conflict retry)          │
│             engine/: ExecutionEngine (all state transitions)              │
│                      TaskClaimer (SKIP LOCKED claim + lease)              │
│                      TaskWorker (runs tools, no transaction held)         │
│                      WorkerPool (N slots per node)                        │
│                      LeaseRecoveryJob, WorkerScheduler, RetryPolicy       │
│  schedule   ScheduleController -> ScheduleService; ScheduleJob (cron)     │
│  tool       ToolRegistry (allowlist) + 4 ToolHandlers                     │
│  ai         AiGateway <- FakeAiGateway, PromptTemplates, ProposalService  │
│  audit      EventRecorder -> audit_events + outbox_events (same tx)       │
└───────────────┬──────────────────────────────────────────────────────────┘
                │ JDBC (Hikari, 8 connections)
┌───────────────▼────────────┐
│ PostgreSQL 16 (Flyway V1-8)│
└────────────────────────────┘
```

## Module responsibilities

| Package | Owns | Never does |
|---|---|---|
| `identity` | users, workspaces, memberships, tokens, per-request authorization | business state |
| `workflow` | definitions, immutable versions, validation, publishing | executions |
| `execution` | executions, tasks, dependencies, approvals, scheduling, claiming, recovery | tool logic |
| `schedule` | cron schedules, fire times | task state (it calls `ExecutionEngine.startScheduled`) |
| `tool` | the allowlist and each tool's parameter schema and behaviour | DB access |
| `ai` | model calls, prompt versions, call log, proposals | publishing or running workflows |
| `audit` | audit rows and outbox rows | decisions |

## Key flows

### Publish
`POST /workflows/{id}/publish` → lock the definition row → re-parse the version JSON → `WorkflowValidator.validateForRole` → if errors: 422 Problem Details with the list → else archive the old PUBLISHED version (flush first because of the partial unique index) → mark this one PUBLISHED → audit.

### Start an execution (one transaction)
1. Idempotency-Key already used in this workspace? Return that execution (200).
2. Load the PUBLISHED version, validate again for the caller's role.
3. Insert `workflow_executions` (PENDING → RUNNING), one `task_executions` row per task (BLOCKED, `requires_approval` = task flag OR tool policy), then the `task_dependencies` rows.
4. `advance()`: every BLOCKED task whose prerequisites all SUCCEEDED becomes READY (or WAITING_FOR_APPROVAL + an `approval_requests` row). Recompute the execution status.
5. Each change writes audit + outbox rows. Commit. A unique-constraint race on the idempotency key is caught and the winner is returned.

### Worker loop (`WorkerPool` + `TaskWorker`)
`WorkerPool.fill()` takes a free slot, claims a task for it and runs it on a virtual thread, until no slot is free or nothing is claimable. It runs on every poll (500 ms) and again whenever a task finishes, so dependents start without waiting for the poll. Each slot is its own lease owner (`worker-ab12cd34#2`). For each task:
1. **Claim** (short tx): the SKIP LOCKED UPDATE in `TaskClaimer`; load the task's params and its prerequisites' outputs; record `TASK_STARTED`.
2. **Run** (no tx, no locks): re-check the requester still has the tool's role; validate params; run the handler on a virtual thread with the tool's timeout, renewing the lease every third of its duration; if the lease was lost, interrupt the handler; cap output at 16 KB.
3. **Complete** (short tx): lock the execution row; accept the result only if the task is still RUNNING under this worker and attempt; then SUCCEEDED → `advance()`, or retryable failure with attempts left → RETRY_WAIT with backoff, or FAILED → fail the execution and cancel tasks that have not started.

### Lease recovery
Every 5 s: find RUNNING tasks with `lease_expires_at < now()`; for each, lock its execution, re-check, then RETRY_WAIT (attempts left) or TIMED_OUT + fail the execution.

### Cron schedules (`ScheduleJob`)
Every second, on each worker node: find enabled schedules with `next_fire_at` in the past. For each, in one transaction: claim the row (`FOR UPDATE SKIP LOCKED`, conditions re-checked), read the creator's current role, start the run with `scheduled_for = next_fire_at`, and set `next_fire_at` to the first fire time after now. If the run cannot start, that transaction rolls back and a second one stores the reason and moves on.

### Time limits (`DeadlineJob`)
Every 5 s, on each worker node: find PENDING approvals with `expires_at` in the past, then open runs with `deadline_at` in the past. For each, lock the execution, re-check, then:
- **Approval expired:** approval EXPIRED, task FAILED (`APPROVAL_EXPIRED`), execution FAILED, as for a rejection.
- **Run past its deadline:** execution TIMED_OUT, tasks that have not started and pending approvals are cancelled. A RUNNING task finishes and records its result.

Between two runs of the job the limits still hold: the claim query skips runs past their deadline, and a late decision gets a 409. An operator retry gives the run a new deadline and the task a new approval.

### Approval
Approve: lock execution → approval must be PENDING → task WAITING_FOR_APPROVAL → READY → `advance()` (execution back to RUNNING). Reject: task FAILED (`APPROVAL_REJECTED`) → execution FAILED.

### AI proposal
`POST /workflow-proposals` (no tx while the model runs) → `PromptTemplates.workflowProposal` (versioned; goal passed as data) → `AiGateway.complete` with a timeout → strict parse `{name, workflow}` → `WorkflowValidator.validateForRole` → short tx: save `ai_requests` + `workflow_proposals` (PENDING_REVIEW / INVALID / FAILED). Accept re-validates with the reviewer's role and creates a DRAFT workflow.

## Transaction boundaries

| Operation | Transaction | Locks |
|---|---|---|
| claim | one statement + audit insert | row lock on the claimed task (SKIP LOCKED) |
| tool run | none | none |
| complete / approve / cancel / retry / lease recovery / time limits | one per call, re-run on optimistic conflict (max 3) | `workflow_executions` row FOR UPDATE |
| renew lease | one statement | row lock on the task |
| fire a schedule | one (a second one if the run cannot start) | `workflow_schedules` row FOR UPDATE SKIP LOCKED |
| edit / delete a schedule | one | `workflow_schedules` row FOR UPDATE |
| new version / publish | one | `workflow_definitions` row FOR UPDATE |
| AI call | none during the call; one short tx to save | none |

## Data model (Flyway)

- V1 `users`, `workspaces`, `workspace_members`
- V2 `workflow_definitions` (unique name per workspace), `workflow_versions` (unique `(workflow_id, version_number)`, partial unique index: one PUBLISHED per workflow)
- V3 `workflow_executions` (unique `(workspace_id, idempotency_key)`), `task_executions` (unique `(execution_id, task_key)`, CHECKs: attempts ≤ max, RUNNING ⇒ lease), `task_dependencies`, `approval_requests` (one PENDING per task), `audit_events`, `outbox_events`
- V4 `ai_requests`, `workflow_proposals`
- V5 `inbox_events`
- V6 `workflow_executions.deadline_at`, `approval_requests.expires_at` (CHECKs: open run ⇒ deadline, PENDING approval ⇒ expiry), approval status EXPIRED
- V7 `workflow_schedules`; `workflow_executions.schedule_id`, `scheduled_for` (partial unique index: one run per schedule and fire time)
- V8 `email_deliveries` (one row per email task: provider key, IN_FLIGHT / NOT_SENT / SENT)
- Seed (`db/seed/V100`): three demo users in two workspaces
