package com.orchestrix.ai.proposal;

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

/**
 * AI output held for human review. PENDING_REVIEW: passed validation, waiting for a user.
 * INVALID: parsed but broke validation rules (kept so the user can see why). FAILED: provider
 * error or unparseable output. ACCEPTED / REJECTED: decided by a user.
 */
@Entity
@Table(name = "workflow_proposals")
public class WorkflowProposal {

    public enum Status { PENDING_REVIEW, INVALID, FAILED, ACCEPTED, REJECTED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "workspace_id", nullable = false, updatable = false)
    private Long workspaceId;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @Column(nullable = false, updatable = false)
    private String goal;

    @Column(name = "suggested_name")
    private String suggestedName;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "proposed_json", columnDefinition = "jsonb", updatable = false)
    private String proposedJson;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "validation_errors", columnDefinition = "jsonb")
    private String validationErrors;

    @Column(name = "error_category")
    private String errorCategory;

    @Column(name = "ai_request_id")
    private Long aiRequestId;

    @Column(name = "accepted_workflow_id")
    private Long acceptedWorkflowId;

    @Column(name = "decided_by")
    private Long decidedBy;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "decision_comment")
    private String decisionComment;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected WorkflowProposal() {
    }

    public WorkflowProposal(Long workspaceId, Long requestedBy, String goal, String suggestedName, String proposedJson,
                            Status status, String validationErrors, String errorCategory, Long aiRequestId,
                            Instant createdAt) {
        this.workspaceId = workspaceId;
        this.requestedBy = requestedBy;
        this.goal = goal;
        this.suggestedName = suggestedName;
        this.proposedJson = proposedJson;
        this.status = status;
        this.validationErrors = validationErrors;
        this.errorCategory = errorCategory;
        this.aiRequestId = aiRequestId;
        this.createdAt = createdAt;
    }

    public void accept(Long workflowId, Long userId, Instant now) {
        requireStatus(Status.PENDING_REVIEW);
        status = Status.ACCEPTED;
        acceptedWorkflowId = workflowId;
        decidedBy = userId;
        decidedAt = now;
    }

    public void reject(Long userId, String comment, Instant now) {
        if (status != Status.PENDING_REVIEW && status != Status.INVALID) {
            throw new IllegalStateException("Proposal is " + status);
        }
        status = Status.REJECTED;
        decidedBy = userId;
        decidedAt = now;
        decisionComment = comment;
    }

    private void requireStatus(Status expected) {
        if (status != expected) {
            throw new IllegalStateException("Proposal is " + status + ", expected " + expected);
        }
    }

    public Long getId() {
        return id;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public Long getRequestedBy() {
        return requestedBy;
    }

    public String getGoal() {
        return goal;
    }

    public String getSuggestedName() {
        return suggestedName;
    }

    public String getProposedJson() {
        return proposedJson;
    }

    public Status getStatus() {
        return status;
    }

    public String getValidationErrors() {
        return validationErrors;
    }

    public String getErrorCategory() {
        return errorCategory;
    }

    public Long getAiRequestId() {
        return aiRequestId;
    }

    public Long getAcceptedWorkflowId() {
        return acceptedWorkflowId;
    }

    public Long getDecidedBy() {
        return decidedBy;
    }

    public Instant getDecidedAt() {
        return decidedAt;
    }

    public String getDecisionComment() {
        return decisionComment;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
