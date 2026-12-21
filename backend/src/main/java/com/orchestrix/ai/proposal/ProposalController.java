package com.orchestrix.ai.proposal;

import com.orchestrix.ai.proposal.ProposalDtos.AcceptProposalRequest;
import com.orchestrix.ai.proposal.ProposalDtos.CreateProposalRequest;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.ai.proposal.ProposalDtos.RejectProposalRequest;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.security.CurrentWorkspace;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workflow-proposals")
public class ProposalController {

    private final ProposalService proposals;

    public ProposalController(ProposalService proposals) {
        this.proposals = proposals;
    }

    /** Always 201: the proposal is recorded even when the model failed (status FAILED/INVALID explains why). */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ProposalDto create(@CurrentWorkspace WorkspaceContext ws, @Valid @RequestBody CreateProposalRequest request) {
        return proposals.create(ws, request.goal());
    }

    @GetMapping
    public List<ProposalDto> list(@CurrentWorkspace WorkspaceContext ws) {
        return proposals.list(ws);
    }

    @GetMapping("/{proposalId}")
    public ProposalDto get(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long proposalId) {
        return proposals.get(ws, proposalId);
    }

    @PostMapping("/{proposalId}/accept")
    public ProposalDto accept(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long proposalId,
                              @Valid @RequestBody(required = false) AcceptProposalRequest request) {
        return proposals.accept(ws, proposalId, request == null ? null : request.name());
    }

    @PostMapping("/{proposalId}/reject")
    public ProposalDto reject(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long proposalId,
                              @Valid @RequestBody(required = false) RejectProposalRequest request) {
        return proposals.reject(ws, proposalId, request == null ? null : request.comment());
    }
}
