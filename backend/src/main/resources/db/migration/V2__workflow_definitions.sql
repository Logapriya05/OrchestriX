-- A workflow definition is the named container; each version holds an immutable
-- definition_json. Executions always point at one version, so editing a workflow
-- (creating a new version) never changes an execution that already started.
CREATE TABLE workflow_definitions (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id BIGINT       NOT NULL REFERENCES workspaces (id),
    name         VARCHAR(120) NOT NULL,
    description  VARCHAR(500),
    status       VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    created_by   BIGINT       NOT NULL REFERENCES users (id),
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_workflow_name_per_workspace UNIQUE (workspace_id, name)
);

CREATE TABLE workflow_versions (
    id                BIGSERIAL PRIMARY KEY,
    workflow_id       BIGINT      NOT NULL REFERENCES workflow_definitions (id),
    version_number    INT         NOT NULL CHECK (version_number > 0),
    definition_json   JSONB       NOT NULL,
    schema_version    INT         NOT NULL,
    status            VARCHAR(20) NOT NULL CHECK (status IN ('DRAFT', 'VALIDATED', 'PUBLISHED', 'ARCHIVED')),
    validation_errors JSONB,
    created_by        BIGINT      NOT NULL REFERENCES users (id),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    validated_at      TIMESTAMPTZ,
    published_at      TIMESTAMPTZ,
    CONSTRAINT uq_workflow_version UNIQUE (workflow_id, version_number)
);
-- At most one published version per workflow; the database enforces it, not just the service.
CREATE UNIQUE INDEX uq_one_published_version ON workflow_versions (workflow_id) WHERE status = 'PUBLISHED';
