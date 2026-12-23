-- The claim query wants the oldest claimable task. The old index was ordered by status, so with a long
-- queue PostgreSQL had to read and sort every waiting task to find the lowest id. This one holds the
-- waiting tasks in id order, so the first entry is normally the answer.
CREATE INDEX idx_tasks_claim_order ON task_executions (id) WHERE status IN ('READY', 'RETRY_WAIT');
DROP INDEX idx_tasks_claimable;
