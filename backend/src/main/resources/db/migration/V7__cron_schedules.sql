-- A cron schedule starts the workflow's published version at each fire time.
CREATE TABLE workflow_schedules (
    id                BIGSERIAL PRIMARY KEY,
    workspace_id      BIGINT       NOT NULL REFERENCES workspaces (id),
    workflow_id       BIGINT       NOT NULL REFERENCES workflow_definitions (id),
    cron_expression   VARCHAR(100) NOT NULL,
    timezone          VARCHAR(64)  NOT NULL,
    enabled           BOOLEAN      NOT NULL DEFAULT TRUE,
    next_fire_at      TIMESTAMPTZ,
    last_fired_at     TIMESTAMPTZ,
    last_error        VARCHAR(1000),
    -- Runs started by the schedule use this user's current role.
    created_by        BIGINT       NOT NULL REFERENCES users (id),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_enabled_schedule_has_next_fire CHECK (NOT enabled OR next_fire_at IS NOT NULL)
);
CREATE INDEX idx_schedules_workspace ON workflow_schedules (workspace_id, id);
CREATE INDEX idx_schedules_workflow ON workflow_schedules (workflow_id);
CREATE INDEX idx_schedules_due ON workflow_schedules (next_fire_at) WHERE enabled;

-- Deleting a schedule keeps its runs; they still show the time they were scheduled for.
ALTER TABLE workflow_executions ADD COLUMN schedule_id BIGINT REFERENCES workflow_schedules (id) ON DELETE SET NULL;
ALTER TABLE workflow_executions ADD COLUMN scheduled_for TIMESTAMPTZ;
-- One run per fire time, even if two nodes process the same schedule at once.
CREATE UNIQUE INDEX uq_execution_per_fire_time ON workflow_executions (schedule_id, scheduled_for)
    WHERE schedule_id IS NOT NULL;
