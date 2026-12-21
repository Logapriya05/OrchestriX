-- Every AI call is recorded with provider/model/prompt version, tokens, latency and outcome.
CREATE TABLE ai_requests (
    id             BIGSERIAL PRIMARY KEY,
    workspace_id   BIGINT        NOT NULL REFERENCES workspaces (id),
    requested_by   BIGINT        NOT NULL REFERENCES users (id),
    provider       VARCHAR(40)   NOT NULL,
    model          VARCHAR(80)   NOT NULL,
    prompt_version VARCHAR(40)   NOT NULL,
    input_tokens   INT,
    output_tokens  INT,
    latency_ms     BIGINT        NOT NULL,
    estimated_cost NUMERIC(12, 6) NOT NULL DEFAULT 0,
    status         VARCHAR(20)   NOT NULL CHECK (status IN ('SUCCESS', 'ERROR')),
    error_category VARCHAR(40),
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- AI output is stored as a proposal only. Accepting it creates a draft workflow;
-- it still has to be validated, published and explicitly run by a user.
CREATE TABLE workflow_proposals (
    id                   BIGSERIAL PRIMARY KEY,
    workspace_id         BIGINT       NOT NULL REFERENCES workspaces (id),
    requested_by         BIGINT       NOT NULL REFERENCES users (id),
    goal                 VARCHAR(2000) NOT NULL,
    suggested_name       VARCHAR(120),
    proposed_json        JSONB,
    status               VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING_REVIEW', 'INVALID', 'FAILED', 'ACCEPTED', 'REJECTED')),
    validation_errors    JSONB,
    error_category       VARCHAR(40),
    ai_request_id        BIGINT REFERENCES ai_requests (id),
    accepted_workflow_id BIGINT REFERENCES workflow_definitions (id),
    decided_by           BIGINT REFERENCES users (id),
    decided_at           TIMESTAMPTZ,
    decision_comment     VARCHAR(500),
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_proposals_workspace ON workflow_proposals (workspace_id, id DESC);
