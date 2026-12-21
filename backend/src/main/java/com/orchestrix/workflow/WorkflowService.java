package com.orchestrix.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.workflow.WorkflowDtos.ValidationResult;
import com.orchestrix.workflow.WorkflowDtos.VersionDto;
import com.orchestrix.workflow.WorkflowDtos.WorkflowDetail;
import com.orchestrix.workflow.WorkflowDtos.WorkflowSummary;
import com.orchestrix.workflow.domain.VersionStatus;
import com.orchestrix.workflow.domain.WorkflowDefinition;
import com.orchestrix.workflow.domain.WorkflowDefinitionRepository;
import com.orchestrix.workflow.domain.WorkflowVersion;
import com.orchestrix.workflow.domain.WorkflowVersionRepository;
import com.orchestrix.workflow.spec.ValidationError;
import com.orchestrix.workflow.spec.WorkflowSpec;
import com.orchestrix.workflow.spec.WorkflowSpecParser;
import com.orchestrix.workflow.spec.WorkflowSpecParser.WorkflowSpecParseException;
import com.orchestrix.workflow.spec.WorkflowValidator;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workflow definitions and their immutable versions. A version is created as DRAFT, becomes
 * VALIDATED when the DAG validator accepts it, and only a validated version can be PUBLISHED.
 */
@Service
public class WorkflowService {

    private final WorkflowDefinitionRepository definitions;
    private final WorkflowVersionRepository versions;
    private final WorkflowSpecParser parser;
    private final WorkflowValidator validator;
    private final EventRecorder events;
    private final ObjectMapper mapper;
    private final Clock clock;

    public WorkflowService(WorkflowDefinitionRepository definitions, WorkflowVersionRepository versions,
                           WorkflowSpecParser parser, WorkflowValidator validator, EventRecorder events,
                           ObjectMapper mapper, Clock clock) {
        this.definitions = definitions;
        this.versions = versions;
        this.parser = parser;
        this.validator = validator;
        this.events = events;
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional
    public WorkflowDetail create(WorkspaceContext ctx, String name, String description, JsonNode definition) {
        return toDetail(createDefinition(ctx, name, description, parseStrict(definition), "WORKFLOW_CREATED"));
    }

    /** Also used by AI proposal acceptance: creates the workflow with a DRAFT version 1. */
    @Transactional
    public WorkflowDefinition createDefinition(WorkspaceContext ctx, String name, String description,
                                               WorkflowSpec spec, String auditAction) {
        String trimmed = name.trim();
        if (definitions.existsByWorkspaceIdAndName(ctx.workspaceId(), trimmed)) {
            throw ApiException.conflict("A workflow named '" + trimmed + "' already exists in this workspace");
        }
        Instant now = clock.instant();
        WorkflowDefinition workflow = definitions.save(
                new WorkflowDefinition(ctx.workspaceId(), trimmed, description, ctx.userId(), now));
        versions.save(new WorkflowVersion(workflow.getId(), 1, parser.toJson(spec), schemaVersionOf(spec), ctx.userId(), now));
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), auditAction, "WORKFLOW", workflow.getId(), null,
                Map.of("name", trimmed));
        return workflow;
    }

    @Transactional(readOnly = true)
    public List<WorkflowSummary> list(WorkspaceContext ctx) {
        return definitions.findByWorkspaceIdOrderByUpdatedAtDesc(ctx.workspaceId()).stream()
                .map(w -> new WorkflowSummary(w.getId(), w.getName(), w.getDescription(), w.getStatus(),
                        versions.findFirstByWorkflowIdOrderByVersionNumberDesc(w.getId())
                                .map(WorkflowVersion::getVersionNumber).orElse(null),
                        versions.findByWorkflowIdAndStatus(w.getId(), VersionStatus.PUBLISHED)
                                .map(WorkflowVersion::getVersionNumber).orElse(null),
                        w.getCreatedAt(), w.getUpdatedAt()))
                .toList();
    }

    @Transactional(readOnly = true)
    public WorkflowDetail get(WorkspaceContext ctx, Long workflowId) {
        return toDetail(requireWorkflow(ctx, workflowId));
    }

    @Transactional
    public VersionDto addVersion(WorkspaceContext ctx, Long workflowId, JsonNode definition) {
        WorkflowSpec spec = parseStrict(definition);
        // Lock the workflow row so two concurrent requests cannot compute the same version number.
        WorkflowDefinition workflow = definitions.lockByIdAndWorkspaceId(workflowId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + workflowId));
        int next = versions.findFirstByWorkflowIdOrderByVersionNumberDesc(workflowId)
                .map(v -> v.getVersionNumber() + 1).orElse(1);
        Instant now = clock.instant();
        WorkflowVersion version = versions.save(
                new WorkflowVersion(workflowId, next, parser.toJson(spec), schemaVersionOf(spec), ctx.userId(), now));
        workflow.touch(now);
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "WORKFLOW_VERSION_CREATED", "WORKFLOW", workflowId,
                null, Map.of("versionNumber", next));
        return toDto(version);
    }

    @Transactional
    public ValidationResult validate(WorkspaceContext ctx, Long workflowId, Integer versionNumber) {
        requireWorkflow(ctx, workflowId);
        WorkflowVersion version = requireVersion(workflowId, versionNumber);
        List<ValidationError> errors = runValidation(ctx, version);
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "WORKFLOW_VALIDATED", "WORKFLOW", workflowId, null,
                Map.of("versionNumber", version.getVersionNumber(), "valid", errors.isEmpty()));
        return new ValidationResult(workflowId, version.getVersionNumber(), errors.isEmpty(), version.getStatus().name(), errors);
    }

    @Transactional
    public VersionDto publish(WorkspaceContext ctx, Long workflowId, Integer versionNumber) {
        WorkflowDefinition workflow = definitions.lockByIdAndWorkspaceId(workflowId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + workflowId));
        WorkflowVersion version = requireVersion(workflowId, versionNumber);
        if (version.getStatus() == VersionStatus.PUBLISHED) {
            return toDto(version); // idempotent
        }
        if (version.getStatus() == VersionStatus.ARCHIVED) {
            throw ApiException.conflict("Version " + version.getVersionNumber() + " is archived; create a new version");
        }
        // Always re-validate at publish time: the registry or the caller's role may have changed.
        List<ValidationError> errors = runValidation(ctx, version);
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("Workflow version " + version.getVersionNumber() + " is invalid", errors);
        }
        Instant now = clock.instant();
        versions.findByWorkflowIdAndStatus(workflowId, VersionStatus.PUBLISHED).ifPresent(previous -> {
            previous.archive();
            versions.saveAndFlush(previous); // flush first: the partial unique index allows one PUBLISHED row
        });
        version.publish(now);
        workflow.touch(now);
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "WORKFLOW_PUBLISHED", "WORKFLOW", workflowId, null,
                Map.of("versionNumber", version.getVersionNumber()));
        return toDto(version);
    }

    // --- helpers -------------------------------------------------------------------------------

    public WorkflowDefinition requireWorkflow(WorkspaceContext ctx, Long workflowId) {
        return definitions.findByIdAndWorkspaceId(workflowId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + workflowId));
    }

    private WorkflowVersion requireVersion(Long workflowId, Integer versionNumber) {
        return (versionNumber == null
                ? versions.findFirstByWorkflowIdOrderByVersionNumberDesc(workflowId)
                : versions.findByWorkflowIdAndVersionNumber(workflowId, versionNumber))
                .orElseThrow(() -> ApiException.notFound("Workflow version"));
    }

    private List<ValidationError> runValidation(WorkspaceContext ctx, WorkflowVersion version) {
        WorkflowSpec spec = parser.parse(version.getDefinitionJson());
        List<ValidationError> errors = validator.validateForRole(spec, ctx.role());
        if (version.getStatus() == VersionStatus.DRAFT || version.getStatus() == VersionStatus.VALIDATED) {
            version.recordValidation(errors.isEmpty(), errors.isEmpty() ? null : toJson(errors), clock.instant());
        }
        return errors;
    }

    private WorkflowSpec parseStrict(JsonNode definition) {
        try {
            return parser.parse(definition);
        } catch (WorkflowSpecParseException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private static int schemaVersionOf(WorkflowSpec spec) {
        return spec.schemaVersion() == null ? 0 : spec.schemaVersion();
    }

    private WorkflowDetail toDetail(WorkflowDefinition w) {
        List<VersionDto> versionDtos = versions.findByWorkflowIdOrderByVersionNumberDesc(w.getId()).stream()
                .map(this::toDto).toList();
        return new WorkflowDetail(w.getId(), w.getName(), w.getDescription(), w.getStatus(), w.getCreatedBy(),
                w.getCreatedAt(), w.getUpdatedAt(), versionDtos);
    }

    VersionDto toDto(WorkflowVersion v) {
        return new VersionDto(v.getId(), v.getVersionNumber(), v.getStatus().name(), v.getSchemaVersion(),
                readTree(v.getDefinitionJson()), readTree(v.getValidationErrors()), v.getCreatedAt(),
                v.getValidatedAt(), v.getPublishedAt());
    }

    private JsonNode readTree(String json) {
        if (json == null) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
