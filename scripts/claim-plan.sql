-- Compares the old and new claim queries (TaskClaimer.CLAIM_SQL) when 2,000 tasks are waiting.
-- Everything happens in one transaction that is rolled back, so no data is kept. Local database only,
-- with the V9 migration applied. Explanation: docs/claim-query.md
--
--   docker compose cp scripts/claim-plan.sql db:/tmp/claim-plan.sql
--   docker compose exec db psql -U orchestrix -d orchestrix -f /tmp/claim-plan.sql
\set ON_ERROR_STOP on
BEGIN;
-- Back to the old index, which V9 replaced.
DROP INDEX idx_tasks_claim_order;
CREATE INDEX idx_tasks_claimable ON task_executions (status, next_attempt_at) WHERE status IN ('READY', 'RETRY_WAIT');

INSERT INTO workflow_definitions (workspace_id, name, created_by) VALUES (1, 'claim plan', 1)
RETURNING id AS workflow_id \gset
INSERT INTO workflow_versions (workflow_id, version_number, definition_json, schema_version, status, created_by)
VALUES (:workflow_id, 1, '{}', 1, 'DRAFT', 1) RETURNING id AS version_id \gset

-- 100 finished runs, then table statistics: PostgreSQL now believes that nothing is waiting.
WITH runs AS (
    INSERT INTO workflow_executions (workspace_id, workflow_id, workflow_version_id, requested_by, status, deadline_at)
    SELECT 1, :workflow_id, :version_id, 1, 'COMPLETED', now() + INTERVAL '1 hour' FROM generate_series(1, 100)
    RETURNING id
)
INSERT INTO task_executions (execution_id, task_key, task_type, input_json, status, max_attempts)
SELECT id, 'a' || n, 'http.mock', '{}', 'SUCCEEDED', 3 FROM runs, generate_series(1, 4) n;
ANALYZE workflow_executions;
ANALYZE task_executions;

-- A sudden burst that the statistics do not know about yet.
WITH runs AS (
    INSERT INTO workflow_executions (workspace_id, workflow_id, workflow_version_id, requested_by, status, deadline_at)
    SELECT 1, :workflow_id, :version_id, 1, 'RUNNING', now() + INTERVAL '1 hour' FROM generate_series(1, 2000)
    RETURNING id
)
INSERT INTO task_executions (execution_id, task_key, task_type, input_json, status, max_attempts)
SELECT id, 'a', 'http.mock', '{}', 'READY', 3 FROM runs;

\echo '=== 1. OLD query, statistics out of date'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT c.id
FROM task_executions c
JOIN workflow_executions e ON e.id = c.execution_id
WHERE e.status = 'RUNNING' AND e.deadline_at > now()
  AND (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
ORDER BY c.id
LIMIT 1
FOR UPDATE OF c SKIP LOCKED;

-- The change made by V9.
CREATE INDEX idx_tasks_claim_order ON task_executions (id) WHERE status IN ('READY', 'RETRY_WAIT');
DROP INDEX idx_tasks_claimable;

\echo '=== 2. NEW query, statistics out of date'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT c.id
FROM task_executions c
WHERE (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
  AND (SELECT e.status = 'RUNNING' AND e.deadline_at > now() FROM workflow_executions e WHERE e.id = c.execution_id)
ORDER BY c.id
LIMIT 1
FOR UPDATE OF c SKIP LOCKED;

ANALYZE workflow_executions;
ANALYZE task_executions;

\echo '=== 3. NEW query, statistics up to date'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT c.id
FROM task_executions c
WHERE (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
  AND (SELECT e.status = 'RUNNING' AND e.deadline_at > now() FROM workflow_executions e WHERE e.id = c.execution_id)
ORDER BY c.id
LIMIT 1
FOR UPDATE OF c SKIP LOCKED;

ROLLBACK;
