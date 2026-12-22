package com.orchestrix.execution.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "approval_requests")
public class ApprovalRequest {

    public enum Status { PENDING, APPROVED, REJECTED, CANCELLED, EXPIRED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "workspace_id", nullable = false, updatable = false)
    private Long workspaceId;

    @Column(name = "execution_id", nullable = false, updatable = false)
    private Long executionId;

    @Column(name = "task_execution_id", nullable = false, updatable = false)
    private Long taskExecutionId;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "decided_by")
    private Long decidedBy;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "decision_comment")
    private String decisionComment;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", updatable = false)
    private Instant expiresAt;

    protected ApprovalRequest() {
    }

    public ApprovalRequest(Long workspaceId, Long executionId, Long taskExecutionId, Long requestedBy,
                           Instant now, Instant expiresAt) {
        this.workspaceId = workspaceId;
        this.executionId = executionId;
        this.taskExecutionId = taskExecutionId;
        this.requestedBy = requestedBy;
        this.status = Status.PENDING;
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    public void decide(boolean approved, Long userId, String comment, Instant now) {
        if (status != Status.PENDING) {
            throw new IllegalTransitionException("approval", status, approved ? Status.APPROVED : Status.REJECTED);
        }
        status = approved ? Status.APPROVED : Status.REJECTED;
        decidedBy = userId;
        decidedAt = now;
        decisionComment = comment;
    }

    public void cancel(Instant now) {
        if (status == Status.PENDING) {
            status = Status.CANCELLED;
            decidedAt = now;
        }
    }

    /** Nobody decided in time. decidedBy stays empty: this was not a person's decision. */
    public void expire(Instant now) {
        if (status != Status.PENDING) {
            throw new IllegalTransitionException("approval", status, Status.EXPIRED);
        }
        status = Status.EXPIRED;
        decidedAt = now;
    }

    /** True once the time limit has passed, even if the deadline job has not processed it yet. */
    public boolean isPastExpiry(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    public Long getId() {
        return id;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public Long getExecutionId() {
        return executionId;
    }

    public Long getTaskExecutionId() {
        return taskExecutionId;
    }

    public Long getRequestedBy() {
        return requestedBy;
    }

    public Status getStatus() {
        return status;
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

    public Instant getExpiresAt() {
        return expiresAt;
    }
}
