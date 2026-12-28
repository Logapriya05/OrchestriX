package com.orchestrix.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.orchestrix.workflow.spec.ValidationError;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** Request/response shapes for the workflow API. Entities never leave the service layer. */
public final class WorkflowDtos {

    private WorkflowDtos() {
    }

    public record CreateWorkflowRequest(
            @NotBlank @Size(max = 120) String name,
            @Size(max = 500) String description,
            @NotNull JsonNode definition) {
    }

    public record CreateVersionRequest(@NotNull JsonNode definition) {
    }

    public record WorkflowSummary(Long id, String name, String description, String status,
                                  Integer latestVersion, Integer publishedVersion,
                                  Instant createdAt, Instant updatedAt) {
    }

    /** A version in the workflow detail. {@link VersionDto} adds the definition. */
    public record VersionSummary(Long id, int versionNumber, String status, int schemaVersion,
                                 Instant createdAt, Instant validatedAt, Instant publishedAt) {
    }

    public record VersionDto(Long id, int versionNumber, String status, int schemaVersion, JsonNode definition,
                             JsonNode validationErrors, Instant createdAt, Instant validatedAt, Instant publishedAt) {
    }

    public record WorkflowDetail(Long id, String name, String description, String status, Long createdBy,
                                 Instant createdAt, Instant updatedAt, List<VersionSummary> versions) {
    }

    public record ValidationResult(Long workflowId, int versionNumber, boolean valid, String versionStatus,
                                   List<ValidationError> errors) {
    }
}
