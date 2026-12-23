package com.orchestrix.execution.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

@Entity
@Table(name = "workflow_executions")
public class WorkflowExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "workspace_id", nullable = false, updatable = false)
    private Long workspaceId;

    @Column(name = "workflow_id", nullable = false, updatable = false)
    private Long workflowId;

    /** The immutable version this execution runs. Never changes after creation. */
    @Column(name = "workflow_version_id", nullable = false, updatable = false)
    private Long workflowVersionId;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ExecutionStatus status;

    @Column(name = "idempotency_key", updatable = false)
    private String idempotencyKey;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** When the whole run times out. Set at start and again on an operator retry. */
    @Column(name = "deadline_at")
    private Instant deadlineAt;

    /** Set when a cron schedule started this run: which schedule, and for which fire time. */
    @Column(name = "schedule_id", updatable = false)
    private Long scheduleId;

    @Column(name = "scheduled_for", updatable = false)
    private Instant scheduledFor;

    /** W3C trace context of the request that started the run, so its tasks continue the same trace. */
    @Column(name = "trace_parent", updatable = false)
    private String traceParent;

    /** Who last retried this run although somebody else had rejected one of its approvals. */
    @Column(name = "rejection_overruled_by")
    private Long rejectionOverruledBy;

    @Version
    @Column(name = "lock_version", nullable = false)
    private long lockVersion;

    protected WorkflowExecution() {
    }

    public WorkflowExecution(Long workspaceId, Long workflowId, Long workflowVersionId, Long requestedBy,
                             String idempotencyKey, Instant now, Instant deadlineAt, Long scheduleId,
                             Instant scheduledFor, String traceParent) {
        this.traceParent = traceParent;
        this.workspaceId = workspaceId;
        this.workflowId = workflowId;
        this.workflowVersionId = workflowVersionId;
        this.requestedBy = requestedBy;
        this.idempotencyKey = idempotencyKey;
        this.status = ExecutionStatus.PENDING;
        this.createdAt = now;
        this.deadlineAt = deadlineAt;
        this.scheduleId = scheduleId;
        this.scheduledFor = scheduledFor;
    }

    public void transitionTo(ExecutionStatus next, Instant now) {
        if (status == next) {
            return;
        }
        if (!status.canTransitionTo(next)) {
            throw new IllegalTransitionException("execution", status, next);
        }
        if (next == ExecutionStatus.RUNNING && startedAt == null) {
            startedAt = now;
        }
        if (next.isTerminal()) {
            completedAt = now;
        } else {
            completedAt = null;
            failureReason = null;
        }
        status = next;
    }

    public void extendDeadline(Instant newDeadline) {
        this.deadlineAt = newDeadline;
    }

    public boolean isPastDeadline(Instant now) {
        return deadlineAt != null && !now.isBefore(deadlineAt);
    }

    public void setFailureReason(String reason) {
        this.failureReason = reason == null ? null : truncate(reason, 1000);
    }

    static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    public Long getId() {
        return id;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public Long getWorkflowId() {
        return workflowId;
    }

    public Long getWorkflowVersionId() {
        return workflowVersionId;
    }

    public Long getRequestedBy() {
        return requestedBy;
    }

    public ExecutionStatus getStatus() {
        return status;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public String getTraceParent() {
        return traceParent;
    }

    public Long getRejectionOverruledBy() {
        return rejectionOverruledBy;
    }

    public void setRejectionOverruledBy(Long userId) {
        this.rejectionOverruledBy = userId;
    }

    public Long getScheduleId() {
        return scheduleId;
    }

    public Instant getScheduledFor() {
        return scheduledFor;
    }

    public Instant getDeadlineAt() {
        return deadlineAt;
    }
}
