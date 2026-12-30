package com.orchestrix.workflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** An immutable snapshot of a workflow definition. definition_json is never updated after insert. */
@Entity
@Table(name = "workflow_versions")
public class WorkflowVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "workflow_id", nullable = false, updatable = false)
    private Long workflowId;

    @Column(name = "version_number", nullable = false, updatable = false)
    private int versionNumber;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "definition_json", nullable = false, updatable = false, columnDefinition = "jsonb")
    private String definitionJson;

    @Column(name = "schema_version", nullable = false, updatable = false)
    private int schemaVersion;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private VersionStatus status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "validation_errors", columnDefinition = "jsonb")
    private String validationErrors;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "validated_at")
    private Instant validatedAt;

    @Column(name = "published_at")
    private Instant publishedAt;

    /** Null for a version that was published before this was recorded and has no audit entry. */
    @Column(name = "published_by")
    private Long publishedBy;

    protected WorkflowVersion() {
    }

    public WorkflowVersion(Long workflowId, int versionNumber, String definitionJson, int schemaVersion,
                           Long createdBy, Instant now) {
        this.workflowId = workflowId;
        this.versionNumber = versionNumber;
        this.definitionJson = definitionJson;
        this.schemaVersion = schemaVersion;
        this.status = VersionStatus.DRAFT;
        this.createdBy = createdBy;
        this.createdAt = now;
    }

    public void recordValidation(boolean valid, String errorsJson, Instant now) {
        this.validationErrors = errorsJson;
        this.validatedAt = now;
        if (status == VersionStatus.DRAFT && valid) {
            status = VersionStatus.VALIDATED;
        } else if (status == VersionStatus.VALIDATED && !valid) {
            status = VersionStatus.DRAFT; // e.g. a tool was removed from the registry since
        }
    }

    public void publish(Long userId, Instant now) {
        if (status != VersionStatus.VALIDATED) {
            throw new IllegalStateException("Only a VALIDATED version can be published, was " + status);
        }
        status = VersionStatus.PUBLISHED;
        publishedAt = now;
        publishedBy = userId;
    }

    public void archive() {
        status = VersionStatus.ARCHIVED;
    }

    public Long getId() {
        return id;
    }

    public Long getWorkflowId() {
        return workflowId;
    }

    public int getVersionNumber() {
        return versionNumber;
    }

    public String getDefinitionJson() {
        return definitionJson;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public VersionStatus getStatus() {
        return status;
    }

    public String getValidationErrors() {
        return validationErrors;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Long getPublishedBy() {
        return publishedBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getValidatedAt() {
        return validatedAt;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }
}
