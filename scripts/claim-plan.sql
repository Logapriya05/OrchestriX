-- Shows how PostgreSQL runs the claim query (TaskClaimer.CLAIM_SQL) when 2,000 tasks are waiting.
-- Everything happens in one transaction that is rolled back, so no data is kept. Local database only.
--
--   docker compose cp scripts/claim-plan.sql db:/tmp/claim-plan.sql
--   docker compose exec db psql -U orchestrix -d orchestrix -f /tmp/claim-plan.sql
\set ON_ERROR_STOP on
BEGIN;

INSERT INTO workflow_definitions (workspace_id, name, created_by) VALUES (1, 'claim plan', 1)
RETURNING id AS workflow_id \gset
INSERT INTO workflow_versions (workflow_id, version_number, definition_json, schema_version, status, created_by)
VALUES (:workflow_id, 1, '{}', 1, 'DRAFT', 1) RETURNING id AS version_id \gset

WITH runs AS (
    INSERT INTO workflow_executions (workspace_id, workflow_id, workflow_version_id, requested_by, status, deadline_at)
    SELECT 1, :workflow_id, :version_id, 1, 'RUNNING', now() + INTERVAL '1 hour' FROM generate_series(1, 2000)
    RETURNING id
)
INSERT INTO task_executions (execution_id, task_key, task_type, input_json, status, max_attempts)
SELECT id, 'a', 'http.mock', '{}', 'READY', 3 FROM runs;

-- The SELECT inside CLAIM_SQL. Change it here first, compare the plans, then change TaskClaimer.
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT c.id
FROM task_executions c
JOIN workflow_executions e ON e.id = c.execution_id
WHERE e.status = 'RUNNING' AND e.deadline_at > now()
  AND (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
ORDER BY c.id
LIMIT 1
FOR UPDATE OF c SKIP LOCKED;

ROLLBACK;
