package com.orchestrix.execution;

import com.orchestrix.common.observability.OrchestrixMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.audit.AuditEventRepository;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.ApprovalDto;
import com.orchestrix.execution.ExecutionDtos.AttemptDto;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.ExecutionSummary;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionDtos.TimelineEntry;
import com.orchestrix.execution.domain.ApprovalRequest;
import com.orchestrix.execution.domain.ApprovalRequestRepository;
import com.orchestrix.execution.domain.ExecutionStatus;
import com.orchestrix.execution.domain.TaskExecution;
import com.orchestrix.execution.domain.TaskExecutionRepository;
import com.orchestrix.execution.domain.WorkflowExecution;
import com.orchestrix.execution.domain.WorkflowExecutionRepository;
import com.orchestrix.execution.engine.ApprovalRule;
import com.orchestrix.execution.engine.ConcurrencyRetry;
import com.orchestrix.execution.engine.ExecutionEngine;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.workflow.domain.WorkflowDefinitionRepository;
import com.orchestrix.workflow.domain.WorkflowVersionRepository;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** API-facing facade: workspace scoping, retries on lock conflicts, and entity -> DTO mapping. */
@Service
public class ExecutionService {

    private final ExecutionEngine engine;
    private final ConcurrencyRetry retry;
    private final WorkflowExecutionRepository executions;
    private final TaskExecutionRepository tasks;
    private final ApprovalRequestRepository approvals;
    private final WorkflowDefinitionRepository workflows;
    private final WorkflowVersionRepository versions;
    private final AuditEventRepository audit;
    private final ObjectMapper mapper;
    private final OrchestrixMetrics metrics;
    private final ApprovalRule approvalRule;

    public ExecutionService(ExecutionEngine engine, ConcurrencyRetry retry, WorkflowExecutionRepository executions,
                            TaskExecutionRepository tasks, ApprovalRequestRepository approvals,
                            WorkflowDefinitionRepository workflows, WorkflowVersionRepository versions,
                            AuditEventRepository audit, ObjectMapper mapper,
                            OrchestrixMetrics metrics, ApprovalRule approvalRule) {
        this.approvalRule = approvalRule;
        this.engine = engine;
        this.retry = retry;
        this.executions = executions;
        this.tasks = tasks;
        this.approvals = approvals;
        this.workflows = workflows;
        this.versions = versions;
        this.audit = audit;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    public ExecutionEngine.StartResult start(WorkspaceContext ctx, Long workflowId, String idempotencyKey) {
        ExecutionEngine.StartResult result = startOnce(ctx, workflowId, idempotencyKey);
        metrics.executionStarted(result.created());
        return result;
    }

    private ExecutionEngine.StartResult startOnce(WorkspaceContext ctx, Long workflowId, String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > 100)) {
            throw ApiException.badRequest("Idempotency-Key must be 1-100 characters");
        }
        try {
            return engine.start(ctx, workflowId, idempotencyKey);
        } catch (DataIntegrityViolationException e) {
            // Two requests with the same key raced; the unique constraint let exactly one win.
            if (idempotencyKey != null) {
                return executions.findByWorkspaceIdAndIdempotencyKey(ctx.workspaceId(), idempotencyKey)
                        .map(existing -> ExecutionEngine.repeated(existing, workflowId))
                        .orElseThrow(() -> e);
            }
            throw e;
        }
    }

    public void cancel(WorkspaceContext ctx, Long executionId) {
        retry.run("cancel", () -> {
            engine.cancel(ctx, executionId);
            return null;
        });
    }

    public void retry(WorkspaceContext ctx, Long executionId) {
        retry.run("retry", () -> {
            engine.retry(ctx, executionId);
            return null;
        });
    }

    public void decide(WorkspaceContext ctx, Long approvalId, boolean approved, String comment) {
        retry.run("approval", () -> {
            engine.decideApproval(ctx, approvalId, approved, comment);
            return null;
        });
    }

    @Transactional(readOnly = true)
    public ExecutionDto get(WorkspaceContext ctx, Long executionId) {
        WorkflowExecution execution = executions.findByIdAndWorkspaceId(executionId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Execution " + executionId));
        List<TaskExecution> taskList = tasks.findByExecutionIdOrderByIdAsc(executionId);
        Map<Long, String> keys = taskList.stream().collect(Collectors.toMap(TaskExecution::getId, TaskExecution::getTaskKey));
        Map<Long, List<AttemptDto>> attempts = AttemptHistory.from(audit.findByExecutionIdOrderByIdAsc(executionId), mapper);
        List<TaskDto> taskDtos = taskList.stream().map(t -> new TaskDto(t.getId(), t.getTaskKey(), t.getTaskType(),
                t.getStatus().name(), t.isRequiresApproval(), t.getAttemptCount(), t.getMaxAttempts(),
                t.getDependsOn().stream().map(keys::get).sorted().toList(), read(t.getInputJson()),
                read(t.getOutputJson()), t.getErrorCategory(), t.getErrorMessage(), t.getLeaseOwner(),
                t.getLeaseExpiresAt(), t.getNextAttemptAt(), t.getStartedAt(), t.getCompletedAt(),
                attempts.getOrDefault(t.getId(), List.of()))).toList();
        List<ApprovalRequest> requests = approvals.findByExecutionIdOrderByIdAsc(executionId);
        String refusal = requests.stream().anyMatch(a -> a.getStatus() == ApprovalRequest.Status.PENDING)
                ? approvalRule.refusal(execution, ctx.userId()).orElse(null) : null;
        List<ApprovalDto> approvalDtos = requests.stream()
                .map(a -> new ApprovalDto(a.getId(), a.getTaskExecutionId(), keys.get(a.getTaskExecutionId()),
                        a.getStatus().name(), a.getRequestedBy(), a.getDecidedBy(), a.getDecidedAt(),
                        a.getDecisionComment(), a.getCreatedAt(), a.getExpiresAt(),
                        a.getStatus() == ApprovalRequest.Status.PENDING ? refusal : null))
                .toList();
        return new ExecutionDto(execution.getId(), execution.getWorkflowId(), workflowName(execution.getWorkflowId()),
                execution.getWorkflowVersionId(), versionNumber(execution.getWorkflowVersionId()),
                execution.getStatus().name(), execution.getRequestedBy(), execution.getIdempotencyKey(),
                execution.getFailureReason(), execution.getCreatedAt(), execution.getStartedAt(),
                execution.getCompletedAt(), execution.getDeadlineAt(), execution.getScheduledFor(), taskDtos, approvalDtos);
    }

    @Transactional(readOnly = true)
    public List<TimelineEntry> timeline(WorkspaceContext ctx, Long executionId) {
        if (!executions.existsByIdAndWorkspaceId(executionId, ctx.workspaceId())) {
            throw ApiException.notFound("Execution " + executionId);
        }
        return audit.findByExecutionIdOrderByIdAsc(executionId).stream()
                .map(e -> new TimelineEntry(e.getId(), e.getCreatedAt(), e.getAction(), e.getActorType(),
                        e.getActorId(), e.getActorLabel(), e.getResourceType(), e.getResourceId(), read(e.getMetadata())))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ExecutionSummary> listForWorkflow(WorkspaceContext ctx, Long workflowId) {
        workflows.findByIdAndWorkspaceId(workflowId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + workflowId));
        return summaries(executions.findByWorkflowIdAndWorkspaceIdOrderByIdDesc(workflowId, ctx.workspaceId(),
                PageRequest.of(0, 50)));
    }

    @Transactional(readOnly = true)
    public List<ExecutionSummary> listByStatus(WorkspaceContext ctx, Collection<ExecutionStatus> statuses) {
        return summaries(executions.findByWorkspaceIdAndStatusInOrderByIdDesc(ctx.workspaceId(), statuses,
                PageRequest.of(0, 100)));
    }

    private List<ExecutionSummary> summaries(List<WorkflowExecution> list) {
        Map<Long, String> names = workflows.findAllById(list.stream().map(WorkflowExecution::getWorkflowId).distinct().toList())
                .stream().collect(Collectors.toMap(w -> w.getId(), w -> w.getName()));
        Map<Long, Integer> numbers = versions.findAllById(list.stream().map(WorkflowExecution::getWorkflowVersionId).distinct().toList())
                .stream().collect(Collectors.toMap(v -> v.getId(), v -> v.getVersionNumber(), (a, b) -> a));
        return list.stream().map(e -> new ExecutionSummary(e.getId(), e.getWorkflowId(), names.get(e.getWorkflowId()),
                numbers.getOrDefault(e.getWorkflowVersionId(), 0), e.getStatus().name(), e.getRequestedBy(),
                e.getFailureReason(), e.getCreatedAt(), e.getCompletedAt(), e.getScheduledFor())).toList();
    }

    private String workflowName(Long workflowId) {
        return workflows.findById(workflowId).map(w -> w.getName()).orElse(null);
    }

    private int versionNumber(Long versionId) {
        return versions.findById(versionId).map(v -> v.getVersionNumber()).orElse(0);
    }

    private JsonNode read(String json) {
        if (json == null) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

}
