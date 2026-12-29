package com.orchestrix.execution.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.RunTracing;
import com.orchestrix.execution.domain.ApprovalRequest;
import com.orchestrix.execution.domain.ApprovalRequestRepository;
import com.orchestrix.execution.domain.ExecutionStatus;
import com.orchestrix.execution.domain.TaskExecution;
import com.orchestrix.execution.domain.TaskExecutionRepository;
import com.orchestrix.execution.domain.TaskStatus;
import com.orchestrix.execution.domain.WorkflowExecution;
import com.orchestrix.execution.domain.WorkflowExecutionRepository;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ToolRegistry;
import com.orchestrix.workflow.domain.VersionStatus;
import com.orchestrix.workflow.domain.WorkflowDefinition;
import com.orchestrix.workflow.domain.WorkflowDefinitionRepository;
import com.orchestrix.workflow.domain.WorkflowVersion;
import com.orchestrix.workflow.domain.WorkflowVersionRepository;
import com.orchestrix.workflow.spec.TaskSpec;
import com.orchestrix.workflow.spec.ValidationError;
import com.orchestrix.workflow.spec.WorkflowSpec;
import com.orchestrix.workflow.spec.WorkflowSpecParser;
import com.orchestrix.workflow.spec.WorkflowValidator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The domain service that owns every execution and task state transition. Controllers and
 * workers never set a status themselves; they call one of these methods.
 *
 * Concurrency model:
 * - Each method that changes an execution's tasks first locks the execution row
 *   (FOR NO KEY UPDATE), so changes within one execution are serialized.
 * - Workers claim READY and RETRY_WAIT tasks without that lock using a conditional UPDATE with
 *   FOR UPDATE SKIP LOCKED (see TaskClaimer). Whoever stops a run therefore also locks the
 *   waiting tasks before changing them (see cancelWaitingTasks). Lock order: run, then tasks
 *   by id. A claim holds one task and never waits for the run lock, so the two cannot deadlock.
 * - TaskExecution's @Version column is the safety net for what is left, for example a lease
 *   renewal during lease recovery: an optimistic-lock failure that ConcurrencyRetry re-runs,
 *   instead of a lost update.
 * - Every transition writes an audit row and an outbox row in the same transaction.
 */
@Service
public class ExecutionEngine {

    private static final Logger log = LoggerFactory.getLogger(ExecutionEngine.class);
    private static final Set<TaskStatus> CANCELLABLE = EnumSet.of(
            TaskStatus.BLOCKED, TaskStatus.READY, TaskStatus.RETRY_WAIT, TaskStatus.WAITING_FOR_APPROVAL);
    private static final Set<TaskStatus> RETRYABLE_BY_OPERATOR = EnumSet.of(
            TaskStatus.FAILED, TaskStatus.TIMED_OUT, TaskStatus.CANCELLED);

    private final WorkflowExecutionRepository executions;
    private final TaskExecutionRepository tasks;
    private final ApprovalRequestRepository approvals;
    private final WorkflowDefinitionRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowSpecParser parser;
    private final WorkflowValidator validator;
    private final ToolRegistry tools;
    private final RetryPolicy retryPolicy;
    private final EventRecorder events;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final OrchestrixProperties.Limits limits;
    private final RunTracing tracing;

    public ExecutionEngine(WorkflowExecutionRepository executions, TaskExecutionRepository tasks,
                           ApprovalRequestRepository approvals, WorkflowDefinitionRepository workflows,
                           WorkflowVersionRepository versions, WorkflowSpecParser parser, WorkflowValidator validator,
                           ToolRegistry tools, RetryPolicy retryPolicy, EventRecorder events, ObjectMapper mapper, Clock clock,
                           OrchestrixProperties properties, RunTracing tracing) {
        this.tracing = tracing;
        this.executions = executions;
        this.tasks = tasks;
        this.approvals = approvals;
        this.workflows = workflows;
        this.versions = versions;
        this.parser = parser;
        this.validator = validator;
        this.tools = tools;
        this.retryPolicy = retryPolicy;
        this.events = events;
        this.mapper = mapper;
        this.clock = clock;
        this.limits = properties.limits();
    }

    // --- start ---------------------------------------------------------------------------------

    /**
     * Creates an execution of the workflow's PUBLISHED version: one BLOCKED task per spec task,
     * the dependency rows, then schedules the tasks that have no prerequisites.
     * The idempotency key (optional) makes a repeated request return the first execution.
     */
    @Transactional
    public StartResult start(WorkspaceContext ctx, Long workflowId, String idempotencyKey) {
        if (idempotencyKey != null) {
            var existing = executions.findByWorkspaceIdAndIdempotencyKey(ctx.workspaceId(), idempotencyKey);
            if (existing.isPresent()) {
                return repeated(existing.get(), workflowId);
            }
        }
        return new StartResult(create(ctx, workflowId, idempotencyKey, null, null), true);
    }

    /** The run a repeated request gets back. A key reused for another workflow is a client bug, so say so. */
    public static StartResult repeated(WorkflowExecution existing, Long workflowId) {
        if (!existing.getWorkflowId().equals(workflowId)) {
            throw ApiException.conflict("This Idempotency-Key was already used to run another workflow");
        }
        return new StartResult(existing.getId(), false);
    }

    /**
     * Starts the run for one fire time of a cron schedule, with the rights of the schedule's
     * creator. Joins the caller's transaction, so the run and the schedule's next fire time commit
     * together. The unique (schedule_id, scheduled_for) index is the last guard against a double fire.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Long startScheduled(WorkspaceContext creator, Long workflowId, Long scheduleId, Instant scheduledFor) {
        return create(creator, workflowId, null, scheduleId, scheduledFor);
    }

    private Long create(WorkspaceContext ctx, Long workflowId, String idempotencyKey, Long scheduleId, Instant scheduledFor) {
        WorkflowDefinition workflow = workflows.findByIdAndWorkspaceId(workflowId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + workflowId));
        WorkflowVersion version = versions.findByWorkflowIdAndStatus(workflow.getId(), VersionStatus.PUBLISHED)
                .orElseThrow(() -> ApiException.conflict("Workflow has no published version"));
        WorkflowSpec spec = parser.parse(version.getDefinitionJson());
        // Re-check at run time: the tool registry or the caller's role may have changed since publishing.
        List<ValidationError> errors = validator.validateForRole(spec, ctx.role());
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("Published version is no longer valid", errors);
        }

        Instant now = clock.instant();
        WorkflowExecution execution = executions.save(new WorkflowExecution(
                ctx.workspaceId(), workflow.getId(), version.getId(), ctx.userId(), idempotencyKey, now,
                now.plus(limits.executionTimeout()), scheduleId, scheduledFor, tracing.currentTraceParent()));
        Map<String, TaskExecution> byKey = new LinkedHashMap<>();
        for (TaskSpec taskSpec : spec.tasksOrEmpty()) {
            TaskExecution task = new TaskExecution(execution.getId(), taskSpec.id(), taskSpec.type(),
                    toJson(taskSpec.paramsOrEmpty()), validator.requiresApproval(taskSpec),
                    taskSpec.maxAttemptsOrDefault(), now);
            byKey.put(taskSpec.id(), tasks.save(task));
        }
        tasks.flush(); // assigns ids so the dependency rows can reference them
        for (TaskSpec taskSpec : spec.tasksOrEmpty()) {
            TaskExecution task = byKey.get(taskSpec.id());
            taskSpec.dependsOnOrEmpty().forEach(dep -> task.getDependsOn().add(byKey.get(dep).getId()));
        }
        execution.transitionTo(ExecutionStatus.RUNNING, now);
        Actor actor = scheduleId == null ? Actor.user(ctx.userId()) : Actor.system("scheduler");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("workflowId", workflow.getId());
        details.put("versionNumber", version.getVersionNumber());
        details.put("taskCount", byKey.size());
        if (scheduleId != null) {
            details.put("scheduleId", scheduleId);
            details.put("scheduledFor", scheduledFor.toString());
        }
        events.record(ctx.workspaceId(), actor, "EXECUTION_STARTED", "EXECUTION", execution.getId(), execution.getId(),
                details);
        advance(execution, new ArrayList<>(byKey.values()), actor);
        return execution.getId();
    }

    public record StartResult(Long executionId, boolean created) {
    }

    // --- worker results ------------------------------------------------------------------------

    /**
     * Applies a handler's outcome. Returns false (and changes nothing) when the result is stale:
     * the task is no longer RUNNING under this worker and attempt, for example because its lease
     * expired and lease recovery already rescheduled it.
     */
    @Transactional
    public boolean completeTask(ClaimedTask claim, TaskOutcome outcome) {
        WorkflowExecution execution = lockExecution(claim.executionId());
        TaskExecution task = tasks.findById(claim.taskId()).orElseThrow();
        Actor actor = Actor.worker(claim.workerId());
        if (task.getStatus() != TaskStatus.RUNNING || !claim.workerId().equals(task.getLeaseOwner())
                || task.getAttemptCount() != claim.attempt()) {
            log.warn("Discarding stale result for task {} attempt {} from {}", task.getId(), claim.attempt(), claim.workerId());
            events.audit(execution.getWorkspaceId(), actor, "STALE_RESULT_DISCARDED", "TASK", task.getId(),
                    execution.getId(), Map.of("taskKey", task.getTaskKey(), "attempt", claim.attempt(),
                            "currentStatus", task.getStatus().name()));
            return false;
        }
        Instant now = clock.instant();
        boolean schedulable = execution.getStatus().isSchedulable();
        switch (outcome) {
            case TaskOutcome.Success success -> {
                task.succeed(success.outputJson(), now);
                recordTask(execution, task, actor, "TASK_SUCCEEDED", Map.of("attempt", claim.attempt()), success.audit());
                if (schedulable) {
                    advance(execution, loadTasks(execution), actor);
                }
            }
            case TaskOutcome.Failure failure -> {
                if (failure.retryable() && task.hasAttemptsLeft() && schedulable) {
                    Duration backoff = retryPolicy.delayAfter(claim.attempt());
                    Duration delay = backoff.compareTo(failure.retryNoSoonerThan()) > 0 ? backoff : failure.retryNoSoonerThan();
                    task.scheduleRetry(failure.category(), failure.message(), now.plus(delay));
                    recordTask(execution, task, actor, "TASK_RETRY_SCHEDULED", Map.of("attempt", claim.attempt(),
                            "delayMs", delay.toMillis(), "errorCategory", failure.category(),
                            "error", String.valueOf(failure.message())));
                } else {
                    task.fail(failure.category(), failure.message(), now);
                    recordTask(execution, task, actor, "TASK_FAILED", Map.of("attempt", claim.attempt(),
                            "errorCategory", failure.category(), "error", String.valueOf(failure.message()),
                            "retryable", failure.retryable()));
                    failExecution(execution, "Task '" + task.getTaskKey() + "' failed: " + failure.message(), actor);
                }
            }
        }
        return true;
    }

    /**
     * Lease recovery: the worker holding this task stopped renewing/finishing in time. It may have
     * died before, during or after the tool's effect, and nobody can tell which. An idempotent tool
     * is simply run again. Any other tool fails the run, so a person decides whether to repeat it.
     */
    @Transactional
    public void recoverExpiredLease(Long taskId) {
        Long executionId = tasks.findExecutionIdById(taskId).orElse(null);
        if (executionId == null) {
            return;
        }
        WorkflowExecution execution = lockExecution(executionId);
        TaskExecution task = tasks.findById(taskId).orElseThrow();
        Instant now = clock.instant();
        if (task.getStatus() != TaskStatus.RUNNING || task.getLeaseExpiresAt() == null
                || task.getLeaseExpiresAt().isAfter(now)) {
            return; // finished or re-claimed in the meantime
        }
        Actor actor = Actor.system("lease-recovery");
        String previousOwner = task.getLeaseOwner();
        // An unregistered tool cannot have an effect: the next attempt fails with UNKNOWN_TOOL.
        boolean safeToRepeat = tools.find(task.getTaskType()).map(t -> t.definition().idempotent()).orElse(true);
        if (!safeToRepeat) {
            task.fail("OUTCOME_UNKNOWN", "Worker " + previousOwner + " stopped while running this task, so it may already "
                    + "have taken effect. It was not run again. Check before retrying", now);
            recordTask(execution, task, actor, "TASK_OUTCOME_UNKNOWN", Map.of("previousOwner", previousOwner,
                    "attempt", task.getAttemptCount(), "errorCategory", "OUTCOME_UNKNOWN"));
            failExecution(execution, "Task '" + task.getTaskKey() + "' may or may not have taken effect", actor);
        } else if (task.hasAttemptsLeft() && execution.getStatus().isSchedulable()) {
            Duration delay = retryPolicy.delayAfter(task.getAttemptCount());
            task.scheduleRetry("LEASE_EXPIRED", "Lease held by " + previousOwner + " expired", now.plus(delay));
            recordTask(execution, task, actor, "TASK_LEASE_EXPIRED", Map.of("previousOwner", previousOwner,
                    "attempt", task.getAttemptCount(), "retryInMs", delay.toMillis()));
        } else {
            task.timeOut("Lease held by " + previousOwner + " expired and no attempts are left", now);
            recordTask(execution, task, actor, "TASK_TIMED_OUT", Map.of("previousOwner", previousOwner,
                    "attempt", task.getAttemptCount()));
            failExecution(execution, "Task '" + task.getTaskKey() + "' timed out", actor);
        }
    }

    // --- time limits ---------------------------------------------------------------------------

    /**
     * Nobody answered the approval in time: the gated task fails and so does the run, exactly like
     * a rejection. Returns false (and changes nothing) if it was decided or cancelled meanwhile.
     */
    @Transactional
    public boolean expireApproval(Long approvalId) {
        Long executionId = approvals.findExecutionIdById(approvalId).orElse(null);
        if (executionId == null) {
            return false;
        }
        WorkflowExecution execution = lockExecution(executionId);
        ApprovalRequest approval = approvals.findById(approvalId).orElseThrow();
        Instant now = clock.instant();
        if (approval.getStatus() != ApprovalRequest.Status.PENDING || !approval.isPastExpiry(now)) {
            return false;
        }
        TaskExecution task = tasks.findById(approval.getTaskExecutionId()).orElseThrow();
        Actor actor = Actor.system("approval-expiry");
        approval.expire(now);
        task.fail("APPROVAL_EXPIRED", "Nobody approved or rejected this task in time", now);
        recordTask(execution, task, actor, "APPROVAL_EXPIRED", Map.of("approvalId", approvalId,
                "expiresAt", approval.getExpiresAt().toString()));
        failExecution(execution, "Approval for task '" + task.getTaskKey() + "' expired without a decision", actor);
        return true;
    }

    /**
     * The run is past its overall deadline: it becomes TIMED_OUT and everything not started is
     * cancelled. Like cancel, a RUNNING task is not interrupted and still records its own result.
     */
    @Transactional
    public boolean timeOutExecution(Long executionId) {
        WorkflowExecution execution = lockExecution(executionId);
        if (execution.getStatus().isTerminal() || !execution.isPastDeadline(clock.instant())) {
            return false; // finished or retried in the meantime
        }
        stopExecution(execution, ExecutionStatus.TIMED_OUT, "Run did not finish before its deadline ("
                + execution.getDeadlineAt() + ")", "execution timed out", Actor.system("execution-timeout"));
        return true;
    }

    // --- human actions -------------------------------------------------------------------------

    /**
     * Any member of the workspace may decide, except that nobody may approve a run they started
     * themselves: the gate exists to get a second person's agreement. Rejecting your own request is
     * allowed, because it only stops work that you could also cancel. For the same reason, whoever
     * retried a run that somebody else had rejected needs another person to approve it.
     */
    @Transactional
    public void decideApproval(WorkspaceContext ctx, Long approvalId, boolean approved, String comment) {
        Long executionId = approvals.findExecutionId(approvalId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Approval " + approvalId));
        WorkflowExecution execution = lockExecution(executionId);
        ApprovalRequest approval = approvals.findById(approvalId).orElseThrow();
        if (approval.getStatus() != ApprovalRequest.Status.PENDING) {
            throw ApiException.conflict("Approval is already " + approval.getStatus());
        }
        Instant now = clock.instant();
        if (approval.isPastExpiry(now)) {
            // The deadline job has not processed it yet; a late decision must not slip through.
            throw ApiException.conflict("Approval has expired");
        }
        if (approved && approval.getRequestedBy().equals(ctx.userId())) {
            throw ApiException.forbidden("You started this run, so another member has to approve it");
        }
        if (approved && ctx.userId().equals(execution.getRejectionOverruledBy())) {
            throw ApiException.forbidden("You retried this run after it was rejected, so another member has to approve it");
        }
        TaskExecution task = tasks.findById(approval.getTaskExecutionId()).orElseThrow();
        Actor actor = Actor.user(ctx.userId());
        approval.decide(approved, ctx.userId(), comment, now);
        Map<String, Object> meta = new HashMap<>();
        meta.put("approvalId", approvalId);
        if (comment != null) {
            meta.put("comment", comment);
        }
        if (approved) {
            task.markReady();
            recordTask(execution, task, actor, "APPROVAL_GRANTED", meta);
            advance(execution, loadTasks(execution), actor);
        } else {
            task.fail("APPROVAL_REJECTED", comment == null ? "Approval rejected" : comment, now);
            recordTask(execution, task, actor, "APPROVAL_REJECTED", meta);
            failExecution(execution, "Approval for task '" + task.getTaskKey() + "' was rejected", actor);
        }
    }

    /**
     * Cooperative cancellation. Tasks that have not started are cancelled immediately. A task that
     * is already RUNNING is not interrupted (its external effect may already be happening); its
     * result is still recorded when it finishes, but nothing new is scheduled afterwards.
     */
    @Transactional
    public void cancel(WorkspaceContext ctx, Long executionId) {
        WorkflowExecution execution = lockScoped(ctx, executionId);
        if (!execution.getRequestedBy().equals(ctx.userId()) && !ctx.hasRole(WorkspaceRole.OPERATOR)) {
            throw ApiException.forbidden("Only the requester or an operator can cancel this execution");
        }
        if (execution.getStatus() == ExecutionStatus.CANCELLED) {
            return; // idempotent
        }
        if (execution.getStatus().isTerminal()) {
            throw ApiException.conflict("Execution is already " + execution.getStatus());
        }
        Instant now = clock.instant();
        Actor actor = Actor.user(ctx.userId());
        cancelWaitingTasks(execution, actor, Map.of(), now);
        // Counted after the waiting tasks are locked, so no claim can change the number any more.
        long stillRunning = tasks.countByExecutionIdAndStatus(executionId, TaskStatus.RUNNING);
        approvals.findByExecutionIdAndStatus(execution.getId(), ApprovalRequest.Status.PENDING)
                .forEach(a -> a.cancel(now));
        execution.transitionTo(ExecutionStatus.CANCELLED, now);
        events.record(execution.getWorkspaceId(), actor, "EXECUTION_CANCELLED", "EXECUTION", execution.getId(),
                execution.getId(), Map.of("runningTasksLeftToFinish", stillRunning));
    }

    /**
     * Operator retry of a FAILED/TIMED_OUT execution. Tasks that already SUCCEEDED are kept and
     * not re-run (their side effects already happened); failed, timed-out and cancelled tasks go
     * back to BLOCKED with a fresh attempt budget, and the run gets a fresh deadline.
     */
    @Transactional
    public void retry(WorkspaceContext ctx, Long executionId) {
        WorkflowExecution execution = lockScoped(ctx, executionId);
        if (execution.getStatus() != ExecutionStatus.FAILED && execution.getStatus() != ExecutionStatus.TIMED_OUT) {
            throw ApiException.conflict("Only FAILED or TIMED_OUT executions can be retried; this one is "
                    + execution.getStatus());
        }
        Instant now = clock.instant();
        Actor actor = Actor.user(ctx.userId());
        List<TaskExecution> all = loadTasks(execution);
        int reset = 0;
        for (TaskExecution task : all) {
            if (RETRYABLE_BY_OPERATOR.contains(task.getStatus())) {
                task.resetForRetry();
                reset++;
            }
        }
        boolean overrules = approvals.findByExecutionIdAndStatus(executionId, ApprovalRequest.Status.REJECTED).stream()
                .anyMatch(rejection -> !ctx.userId().equals(rejection.getDecidedBy()));
        execution.setRejectionOverruledBy(overrules ? ctx.userId() : null);
        execution.extendDeadline(now.plus(limits.executionTimeout()));
        execution.transitionTo(ExecutionStatus.RUNNING, now);
        events.record(execution.getWorkspaceId(), actor, "EXECUTION_RETRIED", "EXECUTION", execution.getId(),
                execution.getId(), Map.of("tasksReset", reset));
        advance(execution, all, actor);
    }

    // --- scheduling core -----------------------------------------------------------------------

    /**
     * Deterministic scheduler step. A BLOCKED task becomes READY (or WAITING_FOR_APPROVAL) only
     * when every prerequisite has SUCCEEDED. Then the execution status is recomputed.
     * A cancelled or failed execution never schedules anything.
     */
    private void advance(WorkflowExecution execution, List<TaskExecution> all, Actor actor) {
        if (!execution.getStatus().isSchedulable()) {
            return;
        }
        Map<Long, TaskExecution> byId = all.stream().collect(Collectors.toMap(TaskExecution::getId, Function.identity()));
        Instant now = clock.instant();
        for (TaskExecution task : all) {
            if (task.getStatus() != TaskStatus.BLOCKED) {
                continue;
            }
            boolean depsSucceeded = task.getDependsOn().stream()
                    .allMatch(depId -> byId.get(depId).getStatus() == TaskStatus.SUCCEEDED);
            if (!depsSucceeded) {
                continue;
            }
            if (task.isRequiresApproval()) {
                task.awaitApproval();
                ApprovalRequest approval = approvals.save(new ApprovalRequest(execution.getWorkspaceId(),
                        execution.getId(), task.getId(), execution.getRequestedBy(), now,
                        now.plus(limits.approvalTimeout())));
                recordTask(execution, task, actor, "TASK_WAITING_FOR_APPROVAL", Map.of("approvalId", approval.getId()));
            } else {
                task.markReady();
                recordTask(execution, task, actor, "TASK_READY", Map.of());
            }
        }
        recomputeStatus(execution, all, actor);
    }

    private void recomputeStatus(WorkflowExecution execution, List<TaskExecution> all, Actor actor) {
        ExecutionStatus next;
        if (all.stream().anyMatch(t -> t.getStatus().isActive())) {
            next = ExecutionStatus.RUNNING;
        } else if (all.stream().anyMatch(t -> t.getStatus() == TaskStatus.WAITING_FOR_APPROVAL)) {
            next = ExecutionStatus.WAITING_FOR_APPROVAL;
        } else if (all.stream().allMatch(t -> t.getStatus() == TaskStatus.SUCCEEDED)) {
            next = ExecutionStatus.COMPLETED;
        } else {
            // Nothing can make progress any more (should not happen for a validated DAG).
            failExecution(execution, "No task can make progress", actor);
            return;
        }
        if (next != execution.getStatus()) {
            execution.transitionTo(next, clock.instant());
            events.record(execution.getWorkspaceId(), actor, "EXECUTION_" + next.name(), "EXECUTION",
                    execution.getId(), execution.getId(), Map.of());
        }
    }

    /** Fails the execution and cancels every task that has not started. Running tasks finish on their own. */
    private void failExecution(WorkflowExecution execution, String reason, Actor actor) {
        stopExecution(execution, ExecutionStatus.FAILED, reason, "execution failed", actor);
    }

    private void stopExecution(WorkflowExecution execution, ExecutionStatus finalStatus, String reason,
                               String taskCancelReason, Actor actor) {
        if (execution.getStatus().isTerminal()) {
            return;
        }
        Instant now = clock.instant();
        cancelWaitingTasks(execution, actor, Map.of("reason", taskCancelReason), now);
        approvals.findByExecutionIdAndStatus(execution.getId(), ApprovalRequest.Status.PENDING)
                .forEach(a -> a.cancel(now));
        execution.transitionTo(finalStatus, now);
        execution.setFailureReason(reason);
        events.record(execution.getWorkspaceId(), actor, "EXECUTION_" + finalStatus.name(), "EXECUTION",
                execution.getId(), execution.getId(), Map.of("reason", reason));
    }

    /**
     * Cancels every task that has not started. The caller holds the run lock, which stops results,
     * approvals and recovery, but not claims. Without the task locks, a claim that commits between
     * reading and writing a task would undo the whole transaction, and enough claims in a row would
     * use up every retry. A task that a worker claims first is RUNNING and is left alone.
     */
    private void cancelWaitingTasks(WorkflowExecution execution, Actor actor, Map<String, ?> details, Instant now) {
        for (TaskExecution task : tasks.lockByExecutionIdAndStatusIn(execution.getId(), CANCELLABLE)) {
            task.cancel(now);
            recordTask(execution, task, actor, "TASK_CANCELLED", details);
        }
    }

    // --- helpers -------------------------------------------------------------------------------

    private WorkflowExecution lockExecution(Long executionId) {
        return executions.lockById(executionId).orElseThrow(() -> ApiException.notFound("Execution " + executionId));
    }

    private WorkflowExecution lockScoped(WorkspaceContext ctx, Long executionId) {
        // Existence check scoped by workspace first, so another workspace's id is simply "not found".
        if (!executions.existsByIdAndWorkspaceId(executionId, ctx.workspaceId())) {
            throw ApiException.notFound("Execution " + executionId);
        }
        return lockExecution(executionId);
    }

    private List<TaskExecution> loadTasks(WorkflowExecution execution) {
        return tasks.findByExecutionIdOrderByIdAsc(execution.getId());
    }

    private void recordTask(WorkflowExecution execution, TaskExecution task, Actor actor, String action,
                            Map<String, ?> extra) {
        recordTask(execution, task, actor, action, extra, Map.of());
    }

    private void recordTask(WorkflowExecution execution, TaskExecution task, Actor actor, String action,
                            Map<String, ?> extra, Map<String, ?> auditOnly) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("taskKey", task.getTaskKey());
        meta.put("status", task.getStatus().name());
        meta.putAll(extra);
        events.record(execution.getWorkspaceId(), actor, action, "TASK", task.getId(), execution.getId(), meta,
                auditOnly);
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
