# Architecture

## Components

```
┌──────────── Browser ────────────┐
│ React + TS                      │  served by the app, or by Vite in development (/api proxied to :8080)
└───────────────┬─────────────────┘
                │ JSON + Bearer JWT + X-Workspace-Id
┌───────────────▼───────────────────────────────────────────────────────────┐
│ Spring Boot node: one process (see "What runs where")                     │
│                                                                           │
│  identity   SecurityConfig (JWT), AuthController, WorkspaceController,    │
│             MembershipService, WorkspaceAccessService, @CurrentWorkspace  │
│  workflow   WorkflowController -> WorkflowService                         │
│             spec/: WorkflowSpecParser (strict JSON), WorkflowValidator    │
│  execution  ExecutionController, ApprovalController, AdminController      │
│             ExecutionService (facade, DTOs, lock-conflict retry)          │
│             engine/: ExecutionEngine (every transition except the claim)  │
│                      TaskClaimer (claim to RUNNING in SQL + lease)        │
│                      TaskWorker (runs tools, no transaction held)         │
│                      WorkerPool (N slots per node)                        │
│                      RetryPolicy, ConcurrencyRetry                        │
│                      WorkerScheduler starts the worker node's timed jobs: │
│                        LeaseRecoveryJob, DeadlineJob, WorkerHeartbeat,    │
│                        and RetentionJob, ScheduleJob from their packages  │
│             RetentionJob (deletes old finished runs and events)           │
│  schedule   ScheduleController -> ScheduleService; ScheduleJob (cron)     │
│  tool       ToolRegistry (allowlist) + 4 ToolHandlers, email.send if on   │
│  ai         ProposalService, PromptTemplates, AiGateway <- one of:        │
│               FakeAiGateway (default) or AnthropicAiGateway (if chosen)   │
│  audit      EventRecorder -> audit_events, and outbox_events for run and  │
│               task events (same tx as the change)                         │
│  events     Kafka, off by default: OutboxPublisher, TaskEventConsumer     │
│               (worker nodes only), ConsumerLag, InboxService              │
└───────────────┬───────────────────────────────────┬───────────────────────┘
                │ JDBC (Hikari, 8 connections)      │ only what is switched on
┌───────────────▼────────────┐      ┌───────────────▼───────────────────────┐
│ PostgreSQL 16, Flyway V1-13│      │ Kafka (events), Anthropic API (ai),   │
└────────────────────────────┘      │ Resend (email.send)                   │
                                    └───────────────────────────────────────┘
```

The same as a flow:

```mermaid
flowchart TB
    UI["React UI"] -->|"REST + JWT"| API

    subgraph node["Spring Boot node (one process)"]
        API["API<br/>login, roles, workspaces"]
        AI["AI proposals<br/>drafts only"]
        ENGINE["Execution engine<br/>validation and state changes"]
        WORKER["Worker<br/>4 parallel slots"]
        JOBS["Background jobs<br/>expired leases, time limits,<br/>cron, heartbeat, cleanup"]
        TOOLS["Allowlisted tools"]
        OUTBOX["Outbox publisher<br/>only with Kafka on"]
    end

    API --> AI
    API --> ENGINE
    JOBS --> ENGINE
    JOBS -->|"heartbeat, cleanup"| DB
    WORKER -->|"report result"| ENGINE
    WORKER -->|"run"| TOOLS
    WORKER -->|"claim with lease<br/>SKIP LOCKED"| DB
    ENGINE -->|"state and its records<br/>in one transaction"| DB[("PostgreSQL<br/>source of truth")]
    DB -.->|"outbox events"| OUTBOX
    OUTBOX -.->|"optional"| KAFKA["Kafka"]
    KAFKA -.->|"task ready events"| WORKER
```

### What runs where

Every node runs the same application. `ORCHESTRIX_WORKER_ENABLED=false` makes it an API-only node. Nodes coordinate only through PostgreSQL
(and Kafka, if on).

- **Workers and nodes are different things.** By default a node has 4 worker slots, and each slot owns its own leases.
- **Hosted demo:** one node with API, worker and UI.
- **Crash demo, also in CI:** one API-only node and three worker nodes with one slot each. They are separate processes on one machine, with one PostgreSQL.
- **Two API and two worker containers behind nginx,** on one machine ([setup and results](multi-instance-test.md), ADR-054).
- **Not tested:** nodes on several machines, or failover of PostgreSQL, which is a single point of failure.
  This is not a high-availability setup. Some limits are kept in the memory of each node ([known limitations](known-limitations.md)).
- `demo.wait`, the tool used by the crash demo, exists only with `ORCHESTRIX_WAIT_TOOL_ENABLED=true`.

## States

A task. Changes made in Java go through `TaskStatus.canTransitionTo`, so any other jump throws. The claim does not: `TaskClaimer` sets RUNNING
directly in SQL. There the conditions of the statement do the same job:

- the task is READY, or RETRY_WAIT with `next_attempt_at <= now()`;
- its run is RUNNING and before its deadline;
- the row is not locked by someone else (`FOR UPDATE ... SKIP LOCKED`);
- the `UPDATE` checks once more that the status is READY or RETRY_WAIT.

```mermaid
stateDiagram-v2
    [*] --> BLOCKED
    BLOCKED --> READY: dependencies succeeded
    BLOCKED --> WAITING_FOR_APPROVAL: dependencies succeeded, approval needed
    WAITING_FOR_APPROVAL --> READY: approved by someone who did not start or shape the run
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
| `execution` | executions, tasks, dependencies, approvals, scheduling, claiming, recovery, time limits, worker heartbeats, retention | tool logic |
| `schedule` | cron schedules, fire times | task state (it calls `ExecutionEngine.startScheduled`) |
| `tool` | the allowlist and each tool's parameter schema and behaviour | DB access, with one exception: `email.send` keeps its delivery record in `email_deliveries` through `EmailDeliveryLedger`. No tool reads or writes runs or tasks |
| `ai` | model calls, prompt versions, call log, proposals | publishing or running workflows |
| `audit` | audit rows and outbox rows | decisions |
| `events` | optional Kafka integration: sending outbox rows, reading task events, the inbox, consumer lag | state changes (it hands a task id to `TaskWorker`, which claims it like the poller does) |

## Key flows

### Publish
`POST /workflows/{id}/publish` → lock the definition row → re-parse the version JSON → `WorkflowValidator.validateForRole` → if errors: 422 Problem Details with the list → else archive the old PUBLISHED version (flush first because of the partial unique index) → mark this one PUBLISHED → audit.

### Start an execution (one transaction)
1. Idempotency-Key already used in this workspace? Return that execution (200), or 409 if the key was used for another workflow.
2. Load the PUBLISHED version, validate again for the caller's role.
3. Insert `workflow_executions` (PENDING → RUNNING), one `task_executions` row per task (BLOCKED, `requires_approval` = task flag OR tool policy), then the `task_dependencies` rows.
4. `advance()`: every BLOCKED task whose prerequisites all SUCCEEDED becomes READY (or WAITING_FOR_APPROVAL + an `approval_requests` row). Recompute the execution status.
5. The start and each task that becomes READY or WAITING_FOR_APPROVAL write audit + outbox rows ([what is recorded](#what-is-recorded)). Commit. A unique-constraint race on the idempotency key is caught and the winner is returned.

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

### Sign-in
`login` writes a row in `user_sessions` and signs a token with its id. For every request, Spring Security checks the token's signature and expiry, then `SessionFilter` checks that the row still exists (one lookup by primary key), then `WorkspaceAccessService` reads the account's status and role. If PostgreSQL is away the answer is 503, not 401, so nobody is signed out by an outage.

### Approval
Approve: lock execution → approval must be PENDING and not expired (409) → the approver must not have started the run, written or published its version, last changed its schedule, or retried it after someone else's rejection (403, `ApprovalRule`) → task WAITING_FOR_APPROVAL → READY → `advance()` (execution back to RUNNING). The service checks this, not only the page. The last two reasons are rows in `approval_exclusions`, which are only added ([limits](known-limitations.md#the-approval-rule-is-a-limited-control)). Reject: task FAILED (`APPROVAL_REJECTED`) → execution FAILED.

### AI proposal
`POST /workflow-proposals` → `PromptTemplates.workflowProposal` (versioned; goal passed as data) → three short transactions, with the model call between the first two (ADR-048):

1. **Reserve** (`AiBudget.reserve`): lock the workspace row, add up today's `ai_requests` (UTC, PENDING included), refuse with 429 if the highest estimated price does not fit, otherwise insert a PENDING row at that price. Without a budget (0) there is no lock and no check. The commit releases the lock.
2. **Call** `AiGateway.complete` with a timeout: no transaction, no workspace lock, and nothing is sent again after a lost connection.
3. **Settle** (`AiBudget.settle`): write the estimated cost, tokens, latency and SUCCESS or ERROR to that row. If the server stops before this, the row stays PENDING and counts.
4. **Save the proposal**: strict parse `{name, workflow}` → `WorkflowValidator.validateForRole` → insert `workflow_proposals` (PENDING_REVIEW / INVALID / FAILED). If this fails, the settled cost stays.

Accept re-validates with the reviewer's role and creates a DRAFT workflow.

### Kafka events
`OutboxPublisher` sends `{schemaVersion: 1, eventId, eventType, aggregateType, executionId, resourceId, data}` in id order, with the trace in a `traceparent` header. An advisory lock lets one node publish at a time. If Kafka is unreachable it stops and tries again; each try can hold its transaction for up to 60 s ([known defect](known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection)). An event Kafka can never accept gets `failed_at` and is skipped. `TaskEventConsumer` checks the envelope; an unreadable event goes to `<topic>.dlt` at once, any other failure after three more tries. The publisher runs on every node with Kafka on, the consumer only on worker nodes (ADR-039).

### What is recorded
`EventRecorder` writes in the transaction of the change, so a change and its record are saved together or not at all. Not every single row
change has its own record:

- **Runs and tasks:** an audit row and an outbox row per recorded change. An operator retry writes one `EXECUTION_RETRIED` with the number of
  tasks it reset, not one per task. Tasks created as BLOCKED have no record of their own.
- **Approvals:** a request, a decision and an expiry are recorded with their task. A pending approval that is closed because the run was
  cancelled, failed or timed out has no record of its own; its task's `TASK_CANCELLED` and the run's event show it.
- **Audit row only, no outbox row:** workflow and version changes, schedules, members, AI proposals, and discarded late results.

### Retention (`RetentionJob`)
Every hour, in small transactions: delete finished runs older than 90 days with everything that belongs to them, and old outbox and inbox rows. See [data-retention.md](data-retention.md).

## Transaction boundaries

| Operation | Transaction | Locks |
|---|---|---|
| claim | one statement + audit and outbox insert | claimed task row FOR UPDATE SKIP LOCKED |
| tool run | none held; `email.send` updates its delivery record in short statements of its own | none held |
| complete / approve / cancel / retry / lease recovery / time limits | one per call, re-run on a lock conflict (max 3) | `workflow_executions` row FOR NO KEY UPDATE; whatever stops the run then also locks its tasks that have not started, by id, FOR NO KEY UPDATE |
| renew lease | one statement | row lock on the task |
| fire a schedule | one (a second one if the run cannot start) | `workflow_schedules` row FOR UPDATE SKIP LOCKED |
| edit / delete a schedule | one | `workflow_schedules` row FOR NO KEY UPDATE |
| new version / validate / publish | one | `workflow_definitions` row FOR NO KEY UPDATE |
| sign-in | none during the password check; one read of the user before it, one short read-only tx for the workspaces after it | none |
| AI call | none during the call; one short tx before it to reserve the highest price, one after it for the real cost, then one for the proposal | reserving: `workspaces` row FOR NO KEY UPDATE, only if a budget is set; settling: the `ai_requests` row |

### Two kinds of row lock

- **Written by Hibernate** (`@Lock(PESSIMISTIC_WRITE)`: runs, the waiting tasks of a run that is being stopped, workflows, schedule edits, member changes, proposals, AI budget): on PostgreSQL, Hibernate 6.6.53 sends
  `FOR NO KEY UPDATE`. Two of these still wait for each other, so changes to one run happen one after the other.
- **Written by hand** (claiming a task, firing a schedule, retention, outbox publishing): these really use `FOR UPDATE`, most with `SKIP LOCKED`.

The weaker lock matters. A claim holds a task row and then inserts an audit row that refers to the run. For that foreign key PostgreSQL takes a
`FOR KEY SHARE` lock on the run row, which `FOR UPDATE` would block and `FOR NO KEY UPDATE` does not. With `FOR UPDATE` on the run, a cancel
could hold the run and wait for the task while a claim holds the task and waits for the run: a deadlock. Do not "correct" it to `FOR UPDATE`.

### Stopping a run while workers claim its tasks

A claim does not take the run lock, so holding that lock does not keep tasks from being claimed. A cancel, a permanent failure, a rejection, a time limit and lease recovery
therefore lock the waiting tasks (BLOCKED, READY, RETRY_WAIT, WAITING_FOR_APPROVAL) after the run and before changing them (`ExecutionEngine.cancelWaitingTasks`, ADR-045):

- **The claim was first:** the stop waits until the claim commits. PostgreSQL then checks the status on the current row, finds RUNNING and leaves the task out. If the claim rolls back, the task is still waiting and is cancelled.
- **The stop was first:** `SKIP LOCKED` makes claims pass over the locked tasks and take work of other runs.
- **No deadlock:** the order is always run, then tasks by id. A claim holds one task and never waits for the run lock.
- **RUNNING tasks are not locked,** so their workers can still renew their leases.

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
- V12 `ai_requests.status` may be PENDING: reserved, not settled (ADR-048)
- V13 `user_sessions` with a trigger on `users` (ADR-052); `approval_exclusions`, `workflow_versions.published_by`, `workflow_schedules.updated_by` (ADR-053)
- Seed (`db/seed/V100`): three demo users in two workspaces; only in the `demo` profile or when switched on (ADR-035)
