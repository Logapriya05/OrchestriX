package com.orchestrix.execution;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

public final class ExecutionDtos {

    private ExecutionDtos() {
    }

    public record TaskDto(Long id, String taskKey, String taskType, String status, boolean requiresApproval,
                          int attemptCount, int maxAttempts, List<String> dependsOn, JsonNode input, JsonNode output,
                          String errorCategory, String errorMessage, String leaseOwner, Instant leaseExpiresAt,
                          Instant nextAttemptAt, Instant startedAt, Instant completedAt) {
    }

    public record ApprovalDto(Long id, Long taskExecutionId, String taskKey, String status, Long requestedBy,
                              Long decidedBy, Instant decidedAt, String decisionComment, Instant createdAt,
                              Instant expiresAt) {
    }

    public record ExecutionDto(Long id, Long workflowId, String workflowName, Long workflowVersionId,
                               int versionNumber, String status, Long requestedBy, String idempotencyKey,
                               String failureReason, Instant createdAt, Instant startedAt, Instant completedAt,
                               Instant deadlineAt, Instant scheduledFor, List<TaskDto> tasks,
                               List<ApprovalDto> approvals) {
    }

    public record ExecutionSummary(Long id, Long workflowId, String workflowName, int versionNumber, String status,
                                   Long requestedBy, String failureReason, Instant createdAt, Instant completedAt,
                                   Instant scheduledFor) {
    }

    public record TimelineEntry(Long id, Instant at, String action, String actorType, Long actorId, String actorLabel,
                                String resourceType, Long resourceId, JsonNode details) {
    }

    public record DecisionRequest(@Size(max = 500) String comment) {
    }
}
