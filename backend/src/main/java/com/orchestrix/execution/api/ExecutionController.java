package com.orchestrix.execution.api;

import com.orchestrix.common.limits.WorkspaceRateLimits;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.ExecutionSummary;
import com.orchestrix.execution.ExecutionDtos.TimelineEntry;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.ExecutionEngine;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.identity.security.CurrentWorkspace;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class ExecutionController {

    private final ExecutionService service;
    private final WorkspaceRateLimits rateLimits;

    public ExecutionController(ExecutionService service, WorkspaceRateLimits rateLimits) {
        this.rateLimits = rateLimits;
        this.service = service;
    }

    /** 201 for a new execution; 200 with the original when the Idempotency-Key was already used. */
    @PostMapping("/workflows/{workflowId}/executions")
    public ResponseEntity<ExecutionDto> start(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId,
                                              @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        rateLimits.runStart(ws.workspaceId());
        ExecutionEngine.StartResult result = service.start(ws, workflowId, key);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(service.get(ws, result.executionId()));
    }

    @GetMapping("/workflows/{workflowId}/executions")
    public List<ExecutionSummary> listForWorkflow(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long workflowId) {
        return service.listForWorkflow(ws, workflowId);
    }

    @GetMapping("/executions/{executionId}")
    public ExecutionDto get(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long executionId) {
        return service.get(ws, executionId);
    }

    @GetMapping("/executions/{executionId}/timeline")
    public List<TimelineEntry> timeline(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long executionId) {
        return service.timeline(ws, executionId);
    }

    @PostMapping("/executions/{executionId}/cancel")
    public ExecutionDto cancel(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long executionId) {
        service.cancel(ws, executionId);
        return service.get(ws, executionId);
    }

    /** Operator-only: re-run failed/timed-out/cancelled tasks of a FAILED execution. */
    @PostMapping("/executions/{executionId}/retry")
    public ExecutionDto retry(@CurrentWorkspace(role = WorkspaceRole.OPERATOR) WorkspaceContext ws,
                              @PathVariable Long executionId) {
        service.retry(ws, executionId);
        return service.get(ws, executionId);
    }
}
