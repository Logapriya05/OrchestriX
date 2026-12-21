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

    public enum Status { PENDING, APPROVED, REJECTED, CANCELLED }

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

    protected ApprovalRequest() {
    }

    public ApprovalRequest(Long workspaceId, Long executionId, Long taskExecutionId, Long requestedBy, Instant now) {
        this.workspaceId = workspaceId;
        this.executionId = executionId;
        this.taskExecutionId = taskExecutionId;
        this.requestedBy = requestedBy;
        this.status = Status.PENDING;
        this.createdAt = now;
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
}
