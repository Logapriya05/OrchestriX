CREATE TABLE workflow_executions (
    id                  BIGSERIAL PRIMARY KEY,
    workspace_id        BIGINT      NOT NULL REFERENCES workspaces (id),
    workflow_id         BIGINT      NOT NULL REFERENCES workflow_definitions (id),
    workflow_version_id BIGINT      NOT NULL REFERENCES workflow_versions (id),
    requested_by        BIGINT      NOT NULL REFERENCES users (id),
    status              VARCHAR(30) NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL',
                                                       'COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT')),
    idempotency_key     VARCHAR(100),
    failure_reason      VARCHAR(1000),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at          TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    lock_version        BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT uq_execution_idempotency UNIQUE (workspace_id, idempotency_key)
);
CREATE INDEX idx_executions_workflow ON workflow_executions (workflow_id, id DESC);
CREATE INDEX idx_executions_status ON workflow_executions (workspace_id, status);

CREATE TABLE task_executions (
    id                BIGSERIAL PRIMARY KEY,
    execution_id      BIGINT      NOT NULL REFERENCES workflow_executions (id),
    task_key          VARCHAR(64) NOT NULL,
    task_type         VARCHAR(64) NOT NULL,
    input_json        JSONB       NOT NULL,
    output_json       JSONB,
    error_category    VARCHAR(40),
    error_message     VARCHAR(1000),
    status            VARCHAR(30) NOT NULL CHECK (status IN ('BLOCKED', 'READY', 'RUNNING', 'WAITING_FOR_APPROVAL',
                                                     'RETRY_WAIT', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')),
    requires_approval BOOLEAN     NOT NULL DEFAULT FALSE,
    attempt_count     INT         NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    max_attempts      INT         NOT NULL CHECK (max_attempts BETWEEN 1 AND 10),
    lease_owner       VARCHAR(100),
    lease_expires_at  TIMESTAMPTZ,
    next_attempt_at   TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at        TIMESTAMPTZ,
    completed_at      TIMESTAMPTZ,
    version           BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT uq_task_key_per_execution UNIQUE (execution_id, task_key),
    -- Retries can never exceed the configured ceiling, even if application code is wrong.
    CONSTRAINT ck_attempts_within_limit CHECK (attempt_count <= max_attempts),
    -- A RUNNING task always has a lease, so a crashed worker cannot hold it forever.
    CONSTRAINT ck_running_has_lease CHECK (status <> 'RUNNING' OR (lease_owner IS NOT NULL AND lease_expires_at IS NOT NULL))
);
-- Claim query: find claimable tasks quickly.
CREATE INDEX idx_tasks_claimable ON task_executions (status, next_attempt_at) WHERE status IN ('READY', 'RETRY_WAIT');
-- Lease recovery query: find RUNNING tasks whose lease expired.
CREATE INDEX idx_tasks_lease ON task_executions (lease_expires_at) WHERE status = 'RUNNING';

CREATE TABLE task_dependencies (
    task_execution_id  BIGINT NOT NULL REFERENCES task_executions (id),
    depends_on_task_id BIGINT NOT NULL REFERENCES task_executions (id),
    PRIMARY KEY (task_execution_id, depends_on_task_id),
    CONSTRAINT ck_no_self_dependency CHECK (task_execution_id <> depends_on_task_id)
);

CREATE TABLE approval_requests (
    id                BIGSERIAL PRIMARY KEY,
    workspace_id      BIGINT      NOT NULL REFERENCES workspaces (id),
    execution_id      BIGINT      NOT NULL REFERENCES workflow_executions (id),
    task_execution_id BIGINT      NOT NULL REFERENCES task_executions (id),
    requested_by      BIGINT      NOT NULL REFERENCES users (id),
    status            VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    decided_by        BIGINT REFERENCES users (id),
    decided_at        TIMESTAMPTZ,
    decision_comment  VARCHAR(500),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Only one open approval per task at a time.
CREATE UNIQUE INDEX uq_pending_approval_per_task ON approval_requests (task_execution_id) WHERE status = 'PENDING';
CREATE INDEX idx_approvals_workspace ON approval_requests (workspace_id, status);

-- Audit trail: who did what. Rows with execution_id form the execution timeline.
CREATE TABLE audit_events (
    id            BIGSERIAL PRIMARY KEY,
    workspace_id  BIGINT      NOT NULL REFERENCES workspaces (id),
    actor_type    VARCHAR(20) NOT NULL CHECK (actor_type IN ('USER', 'WORKER', 'SYSTEM')),
    actor_id      BIGINT REFERENCES users (id),
    actor_label   VARCHAR(100),
    action        VARCHAR(60) NOT NULL,
    resource_type VARCHAR(40) NOT NULL,
    resource_id   BIGINT      NOT NULL,
    execution_id  BIGINT REFERENCES workflow_executions (id),
    metadata      JSONB,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_execution ON audit_events (execution_id, id) WHERE execution_id IS NOT NULL;
CREATE INDEX idx_audit_workspace ON audit_events (workspace_id, id DESC);

-- Transactional outbox: written in the same transaction as the state change it describes.
-- A publisher (Kafka) is deferred; until then rows stay unpublished and act as a durable event log.
CREATE TABLE outbox_events (
    id             BIGSERIAL PRIMARY KEY,
    aggregate_type VARCHAR(40)  NOT NULL,
    aggregate_id   BIGINT       NOT NULL,
    event_type     VARCHAR(60)  NOT NULL,
    payload        JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ,
    attempts       INT          NOT NULL DEFAULT 0
);
CREATE INDEX idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;
