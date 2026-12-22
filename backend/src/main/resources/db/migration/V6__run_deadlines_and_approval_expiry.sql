-- A run has an overall deadline, and an approval request expires if nobody decides in time.
-- The application sets both from orchestrix.limits.* when it creates (or retries) the row.
ALTER TABLE workflow_executions ADD COLUMN deadline_at TIMESTAMPTZ;
ALTER TABLE approval_requests ADD COLUMN expires_at TIMESTAMPTZ;

-- Rows already open when this migration runs get the default limits, counted from now.
UPDATE workflow_executions SET deadline_at = now() + INTERVAL '72 hours'
WHERE status IN ('PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL');
UPDATE approval_requests SET expires_at = now() + INTERVAL '24 hours' WHERE status = 'PENDING';

-- An open row must always have a limit; finished rows from before this migration may have none.
ALTER TABLE workflow_executions ADD CONSTRAINT ck_open_execution_has_deadline
    CHECK (status NOT IN ('PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL') OR deadline_at IS NOT NULL);
ALTER TABLE approval_requests ADD CONSTRAINT ck_pending_approval_has_expiry
    CHECK (status <> 'PENDING' OR expires_at IS NOT NULL);

ALTER TABLE approval_requests DROP CONSTRAINT approval_requests_status_check;
ALTER TABLE approval_requests ADD CONSTRAINT approval_requests_status_check
    CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'EXPIRED'));

-- Deadline sweep queries (DeadlineJob).
CREATE INDEX idx_executions_deadline ON workflow_executions (deadline_at)
    WHERE status IN ('PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL');
CREATE INDEX idx_approvals_expiry ON approval_requests (expires_at) WHERE status = 'PENDING';
