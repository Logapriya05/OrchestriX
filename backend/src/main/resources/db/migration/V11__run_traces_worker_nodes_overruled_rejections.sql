-- W3C trace context ("00-<trace id>-<span id>-<flags>"), so the trace of a request continues in the
-- worker that runs its tasks and in the events that are published later.
ALTER TABLE workflow_executions ADD COLUMN trace_parent VARCHAR(64);
ALTER TABLE outbox_events ADD COLUMN trace_parent VARCHAR(64);

-- One row per process that runs tasks. A process that stops updating last_seen_at counts as gone.
CREATE TABLE worker_nodes (
    worker_id    VARCHAR(64) PRIMARY KEY,
    slots        INTEGER     NOT NULL CHECK (slots > 0),
    last_seen_at TIMESTAMPTZ NOT NULL
);

-- Whoever retries a run that somebody else rejected may not approve it as well.
ALTER TABLE workflow_executions ADD COLUMN rejection_overruled_by BIGINT REFERENCES users (id);
