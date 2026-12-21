package com.orchestrix.execution.api;

import com.orchestrix.execution.ExecutionDtos.DecisionRequest;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.security.CurrentWorkspace;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalController {

    private final ExecutionService service;

    public ApprovalController(ExecutionService service) {
        this.service = service;
    }

    @PostMapping("/{approvalId}/approve")
    public ResponseEntity<Void> approve(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long approvalId,
                                        @Valid @RequestBody(required = false) DecisionRequest body) {
        service.decide(ws, approvalId, true, body == null ? null : body.comment());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{approvalId}/reject")
    public ResponseEntity<Void> reject(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long approvalId,
                                       @Valid @RequestBody(required = false) DecisionRequest body) {
        service.decide(ws, approvalId, false, body == null ? null : body.comment());
        return ResponseEntity.noContent().build();
    }
}
