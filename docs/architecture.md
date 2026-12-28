# Architecture

## Components

```
┌──────────── Browser ────────────┐
│ React + TS                      │  served by the app, or by Vite in development (/api proxied to :8080)
└───────────────┬─────────────────┘
                │ JSON + Bearer JWT + X-Workspace-Id
┌───────────────▼──────────────────────────────────────────────────────────┐
│ Spring Boot node: one process (see "What runs where")                     │
│                                                                           │
│  identity   SecurityConfig (JWT), AuthController, WorkspaceController,    │
│             MembershipService, WorkspaceAccessService, @CurrentWorkspace  │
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
│  tool       ToolRegistry (allowlist) + 4 ToolHandlers, email.send if on   │
│  ai         AiGateway <- FakeAiGateway, PromptTemplates, ProposalService  │
│  audit      EventRecorder -> audit_events + outbox_events (same tx)       │
└───────────────┬──────────────────────────────────────────────────────────┘
                │ JDBC (Hikari, 8 connections)
┌───────────────▼────────────┐
│ PostgreSQL 16, Flyway V1-11│
└────────────────────────────┘
```

### What runs where

Every node runs the same application. `ORCHESTRIX_WORKER_ENABLED=false` makes it an API-only node. Nodes coordinate only through PostgreSQL
(and Kafka, if on).

- **Workers and nodes are different things.** By default a node has 4 worker slots, and each slot owns its own leases.
- **Hosted demo:** one node with API, worker and UI.
- **Crash demo, also in CI:** one API-only node and three worker nodes with one slot each. They are separate processes on one machine, with one PostgreSQL.
- **Not tested:** nodes on several machines, a load balancer in front of the API, or failover of PostgreSQL, which is a single point of failure.
  This is not a high-availability setup. Some limits are kept in the memory of each node ([known limitations](known-limitations.md)).
- `demo.wait`, the tool used by the crash demo, exists only with `ORCHESTRIX_WAIT_TOOL_ENABLED=true`.

## States

A task. Every change goes through `TaskStatus.canTransitionTo`, so any other jump throws.

```mermaid
stateDiagram-v2
    [*] --> BLOCKED
    BLOCKED --> READY: dependencies succeeded
    BLOCKED --> WAITING_FOR_APPROVAL: dependencies succeeded, approval needed
    WAITING_FOR_APPROVAL --> READY: approved by someone who neither started the run nor retried it after someone else's rejection
    WAITING_FOR_APPROVAL --> FAILED: rejected or expired
    READY --> RUNNING: claimed with a lease
    RUNNING --> SUCCEEDED
    RUNNING --> RETRY_WAIT: temporary error, or lease expired and safe to repeat
    RETRY_WAIT --> RUNNING: claimed again
    RUNNING --> FAILED: permanent error, or outcome unknown
    RUNNING --> TIMED_OUT: lease expired, no attempts left
    FAILED --> BLOCKED: operator retry
    TIMED_OUT --> BLOCKED: operator retry
    CANCELLED --> BLOCKED: operator retry
```

BLOCKED, READY, WAITING_FOR_APPROVAL and RETRY_WAIT tasks become CANCELLED when their run is cancelled, fails or times out.

A run:

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING
    RUNNING --> WAITING_FOR_APPROVAL: only approvals are left to wait for
    WAITING_FOR_APPROVAL --> RUNNING: approved
    RUNNING --> COMPLETED: every task succeeded
    RUNNING --> FAILED: a task failed
    WAITING_FOR_APPROVAL --> FAILED: rejected or expired
    RUNNING --> CANCELLED
    WAITING_FOR_APPROVAL --> CANCELLED
    RUNNING --> TIMED_OUT: past its deadline
    WAITING_FOR_APPROVAL --> TIMED_OUT: past its deadline
    FAILED --> RUNNING: operator retry
    TIMED_OUT --> RUNNING: operator retry
```

## A worker dies in the middle of a task

```mermaid
sequenceDiagram
    participant A as Worker A
    participant DB as PostgreSQL
    participant B as Worker B
    A->>DB: claim task (attempt 1, lease 30 s)
    A->>A: run tool
    Note over A: killed
    Note over DB: lease expires
    B->>DB: find expired lease, lock the run
    alt tool is safe to repeat
        B->>DB: RETRY_WAIT
        B->>DB: claim task (attempt 2)
        B->>B: run tool
        B->>DB: SUCCEEDED, dependents READY
    else tool is not safe to repeat
        B->>DB: FAILED with OUTCOME_UNKNOWN
        Note over DB: a person checks, then retries or not
    end
    opt A was only slow and reports now
        A->>DB: result of attempt 1
        DB-->>A: refused, worker and attempt do not match
    end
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
1. Idempotency-Key already used in this workspace? Return that execution (200), or 409 if the key was used for another workflow.
2. Load the PUBLISHED version, validate again for the caller's role.
3. Insert `workflow_executions` (PENDING → RUNNING), one `task_executions` row per task (BLOCKED, `requires_approval` = task flag OR tool policy), then the `task_dependencies` rows.
4. `advance()`: every BLOCKED task whose prerequisites all SUCCEEDED becomes READY (or WAITING_FOR_APPROVAL + an `approval_requests` row). Recompute the execution status.
5. Each change writes audit + outbox rows. Commit. A unique-constraint race on the idempotency key is caught and the winner is returned.

### Worker loop (`WorkerPool` + `TaskWorker`)
`WorkerPool.fill()` takes a free slot, claims a task for it and runs it on a virtual thread, until no slot is free or nothing is claimable. It runs on every poll (500 ms) and again whenever a task finishes, so dependents start without waiting for the poll. Each slot is its own lease owner (`worker-ab12cd34#2`). For each task:
1. **Claim** (short tx): the SKIP LOCKED UPDATE in `TaskClaimer`; load the task's params and its prerequisites' outputs; record `TASK_STARTED` with the fields the tool declares for the audit trail.
2. **Run** (no tx, no locks, in a span of the run's own trace): re-check the requester still has the tool's role; validate params; run the handler on a virtual thread with only its own credentials and the tool's timeout, renewing the lease every third of its duration; if the lease was lost, interrupt the handler; check the output's names and types and cap it at 16 KB.
3. **Complete** (short tx): lock the execution row; accept the result only if the task is still RUNNING under this worker and attempt; then SUCCEEDED → `advance()`, or retryable failure with attempts left → RETRY_WAIT with backoff, or FAILED → fail the execution and cancel tasks that have not started.

### Lease recovery
Every 5 s: find RUNNING tasks with `lease_expires_at < now()`; for each, lock its execution, re-check, then: tool not idempotent → FAILED (`OUTCOME_UNKNOWN`) + fail the execution; attempts left → RETRY_WAIT; otherwise TIMED_OUT + fail the execution.

### Cron schedules (`ScheduleJob`)
Every second, on each worker node: find enabled schedules with `next_fire_at` in the past. For each, in one transaction: claim the row (`FOR UPDATE SKIP LOCKED`, conditions re-checked), read the creator's current role, start the run with `scheduled_for = next_fire_at`, and set `next_fire_at` to the first fire time after now. If the run cannot start, that transaction rolls back and a second one stores the reason and moves on.

### Time limits (`DeadlineJob`)
Every 5 s, on each worker node: find PENDING approvals with `expires_at` in the past, then open runs with `deadline_at` in the past. For each, lock the execution, re-check, then:
- **Approval expired:** approval EXPIRED, task FAILED (`APPROVAL_EXPIRED`), execution FAILED, as for a rejection.
- **Run past its deadline:** execution TIMED_OUT, tasks that have not started and pending approvals are cancelled. A RUNNING task finishes and records its result.

Between two runs of the job the limits still hold: the claim query skips runs past their deadline, and a late decision gets a 409. An operator retry gives the run a new deadline and the task a new approval.

### Approval
Approve: lock execution → the approver must not be the person who started the run or who retried it over someone else's rejection (403) → approval must be PENDING → task WAITING_FOR_APPROVAL → READY → `advance()` (execution back to RUNNING). Who wrote the workflow or edited the schedule is not checked ([limits](known-limitations.md#the-approval-rule-is-a-limited-control)). Reject: task FAILED (`APPROVAL_REJECTED`) → execution FAILED.

### AI proposal
`POST /workflow-proposals` (no tx while the model runs) → `PromptTemplates.workflowProposal` (versioned; goal passed as data) → `AiGateway.complete` with a timeout → short tx: save `ai_requests` with the cost → strict parse `{name, workflow}` → `WorkflowValidator.validateForRole` → second short tx: save `workflow_proposals` (PENDING_REVIEW / INVALID / FAILED). Accept re-validates with the reviewer's role and creates a DRAFT workflow.

### Kafka events
`OutboxPublisher` sends `{schemaVersion: 1, eventId, eventType, aggregateType, executionId, resourceId, data}` in id order, with the trace in a `traceparent` header. An advisory lock lets one node publish at a time. If Kafka is unreachable it stops and tries again; each try can hold its transaction for up to 60 s ([known defect](known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection)). An event Kafka can never accept gets `failed_at` and is skipped. `TaskEventConsumer` checks the envelope; an unreadable event goes to `<topic>.dlt` at once, any other failure after three more tries. The publisher runs on every node with Kafka on, the consumer only on worker nodes (ADR-039).

### Retention (`RetentionJob`)
Every hour, in small transactions: delete finished runs older than 90 days with everything that belongs to them, and old outbox and inbox rows. See [data-retention.md](data-retention.md).

## Transaction boundaries

| Operation | Transaction | Locks |
|---|---|---|
| claim | one statement + audit insert | row lock on the claimed task (SKIP LOCKED) |
| tool run | none | none |
| complete / approve / cancel / retry / lease recovery / time limits | one per call, re-run on optimistic conflict (max 3) | `workflow_executions` row FOR UPDATE |
| renew lease | one statement | row lock on the task |
| fire a schedule | one (a second one if the run cannot start) | `workflow_schedules` row FOR UPDATE SKIP LOCKED |
| edit / delete a schedule | one | `workflow_schedules` row FOR UPDATE |
| new version / validate / publish | one | `workflow_definitions` row FOR UPDATE |
| sign-in | none during the password check; one read of the user before it, one short read-only tx for the workspaces after it | none |
| AI call | none during the call; one short tx for the call and its cost, then one for the proposal | none |

## Data model (Flyway)

- V1 `users`, `workspaces`, `workspace_members`
- V2 `workflow_definitions` (unique name per workspace), `workflow_versions` (unique `(workflow_id, version_number)`, partial unique index: one PUBLISHED per workflow)
- V3 `workflow_executions` (unique `(workspace_id, idempotency_key)`), `task_executions` (unique `(execution_id, task_key)`, CHECKs: attempts ≤ max, RUNNING ⇒ lease), `task_dependencies`, `approval_requests` (one PENDING per task), `audit_events`, `outbox_events`
- V4 `ai_requests`, `workflow_proposals`
- V5 `inbox_events`
- V6 `workflow_executions.deadline_at`, `approval_requests.expires_at` (CHECKs: open run ⇒ deadline, PENDING approval ⇒ expiry), approval status EXPIRED
- V7 `workflow_schedules`; `workflow_executions.schedule_id`, `scheduled_for` (partial unique index: one run per schedule and fire time)
- V8 `email_deliveries` (one row per email task: provider key, IN_FLIGHT / NOT_SENT / SENT)
- V9 claim order index: waiting tasks in id order (ADR-023)
- V10 `outbox_events.failed_at`, `last_error`; indexes for retention, the AI budget and lookups by run
- V11 `trace_parent` on runs and events, `worker_nodes`, `workflow_executions.rejection_overruled_by`
- Seed (`db/seed/V100`): three demo users in two workspaces; only in the `demo` profile or when switched on (ADR-035)
