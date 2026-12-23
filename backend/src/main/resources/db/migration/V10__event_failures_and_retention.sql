-- An outbox event that Kafka can never accept (for example, too large) is set aside instead of
-- blocking every event behind it. docs/runbook.md explains how to send it again.
ALTER TABLE outbox_events ADD COLUMN failed_at TIMESTAMPTZ;
ALTER TABLE outbox_events ADD COLUMN last_error VARCHAR(300);

DROP INDEX idx_outbox_unpublished;
CREATE INDEX idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL AND failed_at IS NULL;

-- RetentionJob looks for old rows.
CREATE INDEX idx_outbox_created ON outbox_events (created_at);
CREATE INDEX idx_inbox_processed ON inbox_events (processed_at);
CREATE INDEX idx_executions_completed ON workflow_executions (completed_at) WHERE completed_at IS NOT NULL;
-- Deleting a run looks up its approvals and the dependencies that point at its tasks.
CREATE INDEX idx_approvals_execution ON approval_requests (execution_id);
CREATE INDEX idx_dependencies_target ON task_dependencies (depends_on_task_id);

-- The daily AI budget adds up one workspace's calls since midnight.
CREATE INDEX idx_ai_requests_workspace ON ai_requests (workspace_id, created_at);
