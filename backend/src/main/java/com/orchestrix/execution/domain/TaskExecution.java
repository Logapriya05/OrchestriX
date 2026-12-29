package com.orchestrix.execution.domain;

import com.orchestrix.common.TextLimit;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * One task inside one execution. The @Version column gives optimistic locking: a claim and a
 * lease renewal are plain SQL updates that bump "version", so a transaction that read the task
 * before them fails instead of silently overwriting them.
 */
@Entity
@Table(name = "task_executions")
public class TaskExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "execution_id", nullable = false, updatable = false)
    private Long executionId;

    @Column(name = "task_key", nullable = false, updatable = false)
    private String taskKey;

    @Column(name = "task_type", nullable = false, updatable = false)
    private String taskType;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "input_json", nullable = false, updatable = false, columnDefinition = "jsonb")
    private String inputJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "output_json", columnDefinition = "jsonb")
    private String outputJson;

    @Column(name = "error_category")
    private String errorCategory;

    @Column(name = "error_message")
    private String errorMessage;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TaskStatus status;

    @Column(name = "requires_approval", nullable = false, updatable = false)
    private boolean requiresApproval;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "max_attempts", nullable = false, updatable = false)
    private int maxAttempts;

    @Column(name = "lease_owner")
    private String leaseOwner;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Version
    @Column(nullable = false)
    private long version;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "task_dependencies", joinColumns = @JoinColumn(name = "task_execution_id"))
    @Column(name = "depends_on_task_id")
    private Set<Long> dependsOn = new HashSet<>();

    protected TaskExecution() {
    }

    public TaskExecution(Long executionId, String taskKey, String taskType, String inputJson,
                         boolean requiresApproval, int maxAttempts, Instant now) {
        this.executionId = executionId;
        this.taskKey = taskKey;
        this.taskType = taskType;
        this.inputJson = inputJson;
        this.requiresApproval = requiresApproval;
        this.maxAttempts = maxAttempts;
        this.status = TaskStatus.BLOCKED;
        this.createdAt = now;
    }

    private void transitionTo(TaskStatus next) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalTransitionException("task '" + taskKey + "'", status, next);
        }
        status = next;
    }

    public void markReady() {
        transitionTo(TaskStatus.READY);
    }

    public void awaitApproval() {
        transitionTo(TaskStatus.WAITING_FOR_APPROVAL);
    }

    public void succeed(String output, Instant now) {
        transitionTo(TaskStatus.SUCCEEDED);
        outputJson = output;
        errorCategory = null;
        errorMessage = null;
        finish(now);
    }

    public void scheduleRetry(String category, String message, Instant nextAttempt) {
        transitionTo(TaskStatus.RETRY_WAIT);
        recordError(category, message);
        nextAttemptAt = nextAttempt;
        leaseOwner = null;
        leaseExpiresAt = null;
    }

    public void fail(String category, String message, Instant now) {
        transitionTo(TaskStatus.FAILED);
        recordError(category, message);
        finish(now);
    }

    public void timeOut(String message, Instant now) {
        transitionTo(TaskStatus.TIMED_OUT);
        recordError("LEASE_EXPIRED", message);
        finish(now);
    }

    public void cancel(Instant now) {
        transitionTo(TaskStatus.CANCELLED);
        finish(now);
    }

    /** Operator retry: back to BLOCKED with a fresh attempt budget; the scheduler re-evaluates it. */
    public void resetForRetry() {
        transitionTo(TaskStatus.BLOCKED);
        attemptCount = 0;
        errorCategory = null;
        errorMessage = null;
        nextAttemptAt = null;
        completedAt = null;
        outputJson = null;
    }

    private void finish(Instant now) {
        completedAt = now;
        leaseOwner = null;
        leaseExpiresAt = null;
        nextAttemptAt = null;
    }

    private void recordError(String category, String message) {
        errorCategory = category;
        errorMessage = message == null ? null : TextLimit.shorten(message, 1000);
    }

    public boolean hasAttemptsLeft() {
        return attemptCount < maxAttempts;
    }

    public Long getId() {
        return id;
    }

    public Long getExecutionId() {
        return executionId;
    }

    public String getTaskKey() {
        return taskKey;
    }

    public String getTaskType() {
        return taskType;
    }

    public String getInputJson() {
        return inputJson;
    }

    public String getOutputJson() {
        return outputJson;
    }

    public String getErrorCategory() {
        return errorCategory;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public boolean isRequiresApproval() {
        return requiresApproval;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public String getLeaseOwner() {
        return leaseOwner;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public Set<Long> getDependsOn() {
        return dependsOn;
    }
}
