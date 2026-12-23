package com.orchestrix.workflow.api;

import com.orchestrix.common.limits.WorkspaceRateLimits;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.security.CurrentWorkspace;
import com.orchestrix.workflow.WorkflowDtos.CreateVersionRequest;
import com.orchestrix.workflow.WorkflowDtos.CreateWorkflowRequest;
import com.orchestrix.workflow.WorkflowDtos.ValidationResult;
import com.orchestrix.workflow.WorkflowDtos.VersionDto;
import com.orchestrix.workflow.WorkflowDtos.WorkflowDetail;
import com.orchestrix.workflow.WorkflowDtos.WorkflowSummary;
import com.orchestrix.workflow.WorkflowService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workflows")
public class WorkflowController {

    private final WorkflowService workflows;
    private final WorkspaceRateLimits rateLimits;

    public WorkflowController(WorkflowService workflows, WorkspaceRateLimits rateLimits) {
        this.rateLimits = rateLimits;
        this.workflows = workflows;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public WorkflowDetail create(@CurrentWorkspace WorkspaceContext ws, @Valid @RequestBody CreateWorkflowRequest request) {
        rateLimits.workflowChange(ws.workspaceId());
        return workflows.create(ws, request.name(), request.description(), request.definition());
    }

    @GetMapping
    public List<WorkflowSummary> list(@CurrentWorkspace WorkspaceContext ws) {
        return workflows.list(ws);
    }

    @GetMapping("/{workflowId}")
    public WorkflowDetail get(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId) {
        return workflows.get(ws, workflowId);
    }

    @PostMapping("/{workflowId}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    public VersionDto addVersion(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId,
                                 @Valid @RequestBody CreateVersionRequest request) {
        rateLimits.workflowChange(ws.workspaceId());
        return workflows.addVersion(ws, workflowId, request.definition());
    }

    /** Validates the given version (default: latest). Always 200; the body says whether it is valid. */
    @PostMapping("/{workflowId}/validate")
    public ValidationResult validate(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId,
                                     @RequestParam(required = false) Integer version) {
        return workflows.validate(ws, workflowId, version);
    }

    /** Publishes the given version (default: latest). 422 with the error list if it is invalid. */
    @PostMapping("/{workflowId}/publish")
    public VersionDto publish(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId,
                              @RequestParam(required = false) Integer version) {
        return workflows.publish(ws, workflowId, version);
    }
}
