-- A token is accepted only while its session row exists. Signing out deletes the row (ADR-052).
CREATE TABLE user_sessions (
    id         UUID        PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_user_sessions_user ON user_sessions (user_id);
CREATE INDEX idx_user_sessions_expiry ON user_sessions (expires_at);

-- A new password or a new status ends every session of the account. It is a trigger because the application has no page for
-- either change: an administrator makes them with SQL, and must not have to remember a second statement.
CREATE FUNCTION end_sessions_of_changed_user() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM user_sessions WHERE user_id = NEW.id;
    RETURN NULL;
END
$$;
CREATE TRIGGER trg_users_end_sessions
    AFTER UPDATE OF password_hash, status ON users
    FOR EACH ROW
    WHEN (OLD.password_hash IS DISTINCT FROM NEW.password_hash OR OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION end_sessions_of_changed_user();

-- Who published a version, and who last changed a schedule. NULL: not known, or nobody but the creator.
ALTER TABLE workflow_versions ADD COLUMN published_by BIGINT REFERENCES users (id);
UPDATE workflow_versions v SET published_by = a.actor_id
FROM audit_events a
WHERE a.action = 'WORKFLOW_PUBLISHED' AND a.resource_type = 'WORKFLOW' AND a.resource_id = v.workflow_id
  AND a.actor_type = 'USER' AND (a.metadata ->> 'versionNumber')::int = v.version_number;

ALTER TABLE workflow_schedules ADD COLUMN updated_by BIGINT REFERENCES users (id);
UPDATE workflow_schedules s SET updated_by = a.actor_id
FROM (SELECT DISTINCT ON (resource_id) resource_id, actor_id FROM audit_events
      WHERE action = 'SCHEDULE_UPDATED' AND resource_type = 'SCHEDULE' AND actor_type = 'USER' ORDER BY resource_id, id DESC) a
WHERE a.resource_id = s.id;

-- People who may not approve a run, besides its starter and the author and publisher of its version (ADR-053).
-- Rows are only added, so a later retry cannot remove an earlier one.
CREATE TABLE approval_exclusions (
    execution_id BIGINT      NOT NULL REFERENCES workflow_executions (id) ON DELETE CASCADE,
    user_id      BIGINT      NOT NULL REFERENCES users (id),
    reason       VARCHAR(30) NOT NULL CHECK (reason IN ('SCHEDULE_CHANGED', 'REJECTION_OVERRULED')),
    PRIMARY KEY (execution_id, user_id, reason)
);
-- Runs that can still ask for an approval, also after a retry: who had changed the schedule before the run started...
INSERT INTO approval_exclusions (execution_id, user_id, reason)
SELECT e.id, a.actor_id, 'SCHEDULE_CHANGED'
FROM workflow_executions e
CROSS JOIN LATERAL (SELECT actor_id FROM audit_events
      WHERE action = 'SCHEDULE_UPDATED' AND resource_type = 'SCHEDULE' AND actor_type = 'USER' AND resource_id = e.schedule_id
        AND workspace_id = e.workspace_id AND created_at <= e.created_at ORDER BY id DESC LIMIT 1) a
WHERE e.schedule_id IS NOT NULL AND e.status NOT IN ('COMPLETED', 'CANCELLED');
-- ...and everyone who retried it after somebody else's rejection. The old column knew only the last one.
INSERT INTO approval_exclusions (execution_id, user_id, reason)
SELECT id, rejection_overruled_by, 'REJECTION_OVERRULED' FROM workflow_executions WHERE rejection_overruled_by IS NOT NULL
UNION
SELECT a.execution_id, a.actor_id, 'REJECTION_OVERRULED'
FROM audit_events a
JOIN workflow_executions e ON e.id = a.execution_id AND e.status NOT IN ('COMPLETED', 'CANCELLED')
JOIN approval_requests r ON r.execution_id = a.execution_id AND r.status = 'REJECTED'
     AND r.decided_by <> a.actor_id AND r.decided_at <= a.created_at
WHERE a.action = 'EXECUTION_RETRIED' AND a.actor_type = 'USER';
