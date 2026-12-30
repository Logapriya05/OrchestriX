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
import com.orchestrix.workflow.WorkflowDtos.VersionSummary;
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
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workflow definitions and their immutable versions. A version is created as DRAFT, becomes
 * VALIDATED when the DAG validator accepts it, and only a validated version can be PUBLISHED.
 */
@Service
public class WorkflowService {

    private static final String UNIQUE_NAME = "uq_workflow_name_per_workspace";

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
        String json = toStoredJson(spec);
        if (definitions.existsByWorkspaceIdAndName(ctx.workspaceId(), trimmed)) {
            throw nameTaken(trimmed);
        }
        Instant now = clock.instant();
        WorkflowDefinition workflow;
        try {
            workflow = definitions.saveAndFlush(
                    new WorkflowDefinition(ctx.workspaceId(), trimmed, description, ctx.userId(), now));
        } catch (DataIntegrityViolationException e) {
            // Another request took the name after the check above. Any other violation stays an error.
            if (e.getCause() instanceof ConstraintViolationException violation
                    && UNIQUE_NAME.equals(violation.getConstraintName())) {
                throw nameTaken(trimmed);
            }
            throw e;
        }
        versions.save(new WorkflowVersion(workflow.getId(), 1, json, schemaVersionOf(spec), ctx.userId(), now));
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), auditAction, "WORKFLOW", workflow.getId(), null,
                Map.of("name", trimmed));
        return workflow;
    }

    /** The workspace's workflows, last updated first. Pass {@code Pageable.unpaged()} for all of them. */
    @Transactional(readOnly = true)
    public Page<WorkflowSummary> list(WorkspaceContext ctx, Pageable page) {
        return definitions.findListRows(ctx.workspaceId(), page).map(row -> {
            WorkflowDefinition w = row.workflow();
            return new WorkflowSummary(w.getId(), w.getName(), w.getDescription(), w.getStatus(),
                    row.latestVersion(), row.publishedVersion(), w.getCreatedAt(), w.getUpdatedAt());
        });
    }

    @Transactional(readOnly = true)
    public WorkflowDetail get(WorkspaceContext ctx, Long workflowId) {
        return toDetail(requireWorkflow(ctx, workflowId));
    }

    @Transactional(readOnly = true)
    public VersionDto getVersion(WorkspaceContext ctx, Long workflowId, int versionNumber) {
        requireWorkflow(ctx, workflowId);
        return toDto(requireVersion(workflowId, versionNumber));
    }

    @Transactional
    public VersionDto addVersion(WorkspaceContext ctx, Long workflowId, JsonNode definition) {
        WorkflowSpec spec = parseStrict(definition);
        String json = toStoredJson(spec);
        // Lock the workflow row so two concurrent requests cannot compute the same version number.
        WorkflowDefinition workflow = lockWorkflow(ctx, workflowId);
        int next = versions.findFirstByWorkflowIdOrderByVersionNumberDesc(workflowId)
                .map(v -> v.getVersionNumber() + 1).orElse(1);
        Instant now = clock.instant();
        WorkflowVersion version = versions.save(
                new WorkflowVersion(workflowId, next, json, schemaVersionOf(spec), ctx.userId(), now));
        workflow.touch(now);
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "WORKFLOW_VERSION_CREATED", "WORKFLOW", workflowId,
                null, Map.of("versionNumber", next));
        return toDto(version);
    }

    @Transactional
    public ValidationResult validate(WorkspaceContext ctx, Long workflowId, Integer versionNumber) {
        // The same lock as publish(): without it, saving the validation result could write back the old
        // status over a publish that committed in the meantime.
        lockWorkflow(ctx, workflowId);
        WorkflowVersion version = requireVersion(workflowId, versionNumber);
        List<ValidationError> errors = runValidation(ctx, version);
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "WORKFLOW_VALIDATED", "WORKFLOW", workflowId, null,
                Map.of("versionNumber", version.getVersionNumber(), "valid", errors.isEmpty()));
        return new ValidationResult(workflowId, version.getVersionNumber(), errors.isEmpty(), version.getStatus().name(), errors);
    }

    @Transactional
    public VersionDto publish(WorkspaceContext ctx, Long workflowId, Integer versionNumber) {
        WorkflowDefinition workflow = lockWorkflow(ctx, workflowId);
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
        version.publish(ctx.userId(), now);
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

    private WorkflowDefinition lockWorkflow(WorkspaceContext ctx, Long workflowId) {
        return definitions.lockByIdAndWorkspaceId(workflowId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + workflowId));
    }

    private static ApiException nameTaken(String name) {
        return ApiException.conflict("A workflow named '" + name + "' already exists in this workspace");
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

    /** The one place that checks the size: every definition passes here before it is stored. */
    private String toStoredJson(WorkflowSpec spec) {
        String json = parser.toJson(spec);
        if (json.length() > WorkflowSpecParser.MAX_DEFINITION_CHARS) {
            throw ApiException.badRequest("Workflow definition exceeds " + WorkflowSpecParser.MAX_DEFINITION_CHARS + " characters");
        }
        return json;
    }

    private static int schemaVersionOf(WorkflowSpec spec) {
        return spec.schemaVersion() == null ? 0 : spec.schemaVersion();
    }

    private WorkflowDetail toDetail(WorkflowDefinition w) {
        List<VersionSummary> summaries = versions.findRowsByWorkflowIdOrderByVersionNumberDesc(w.getId()).stream()
                .map(v -> new VersionSummary(v.id(), v.versionNumber(), v.status().name(), v.schemaVersion(),
                        v.createdAt(), v.validatedAt(), v.publishedAt())).toList();
        return new WorkflowDetail(w.getId(), w.getName(), w.getDescription(), w.getStatus(), w.getCreatedBy(),
                w.getCreatedAt(), w.getUpdatedAt(), summaries);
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
