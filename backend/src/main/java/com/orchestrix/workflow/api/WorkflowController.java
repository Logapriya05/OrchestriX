package com.orchestrix.workflow.api;

import com.orchestrix.common.api.ApiException;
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
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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

    static final String TOTAL_COUNT_HEADER = "X-Total-Count";
    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final int MAX_PAGE_SIZE = 100;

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

    /**
     * Last updated first. With page (from 0) or size, one page; without both, every workflow, as before
     * paging existed. The body is a plain array either way; X-Total-Count says how many there are in total.
     */
    @GetMapping
    public ResponseEntity<List<WorkflowSummary>> list(@CurrentWorkspace WorkspaceContext ws,
                                                      @RequestParam(required = false) Integer page,
                                                      @RequestParam(required = false) Integer size) {
        Page<WorkflowSummary> result = workflows.list(ws, pageRequest(page, size));
        return ResponseEntity.ok()
                .header(TOTAL_COUNT_HEADER, String.valueOf(result.getTotalElements()))
                .body(result.getContent());
    }

    private static Pageable pageRequest(Integer page, Integer size) {
        if (page == null && size == null) {
            return Pageable.unpaged();
        }
        int number = page == null ? 0 : page;
        int pageSize = size == null ? DEFAULT_PAGE_SIZE : size;
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        // The database offset is an int, so a page beyond that would fail as a server error.
        if (number < 0 || (long) number * pageSize > Integer.MAX_VALUE) {
            throw ApiException.badRequest("page must be 0 or higher, and page x size at most " + Integer.MAX_VALUE);
        }
        return PageRequest.of(number, pageSize);
    }

    @GetMapping("/{workflowId}")
    public WorkflowDetail get(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId) {
        return workflows.get(ws, workflowId);
    }

    /** One version with its definition; the detail above lists the versions without it. */
    @GetMapping("/{workflowId}/versions/{versionNumber}")
    public VersionDto getVersion(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId,
                                 @PathVariable int versionNumber) {
        return workflows.getVersion(ws, workflowId, versionNumber);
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
        rateLimits.otherChange(ws.workspaceId());
        return workflows.validate(ws, workflowId, version);
    }

    /** Publishes the given version (default: latest). 422 with the error list if it is invalid. */
    @PostMapping("/{workflowId}/publish")
    public VersionDto publish(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId,
                              @RequestParam(required = false) Integer version) {
        rateLimits.otherChange(ws.workspaceId());
        return workflows.publish(ws, workflowId, version);
    }
}
