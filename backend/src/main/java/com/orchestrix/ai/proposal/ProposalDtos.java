package com.orchestrix.ai.proposal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;

public final class ProposalDtos {

    private ProposalDtos() {
    }

    public record CreateProposalRequest(@NotBlank @Size(max = 2000) String goal) {
    }

    public record AcceptProposalRequest(@Size(max = 120) String name) {
    }

    public record RejectProposalRequest(@Size(max = 500) String comment) {
    }

    public record AiCallDto(String provider, String model, String promptVersion, Integer inputTokens,
                            Integer outputTokens, long latencyMs, BigDecimal estimatedCost, String status,
                            String errorCategory) {
    }

    public record ProposalDto(Long id, String goal, String suggestedName, String status, JsonNode workflow,
                              JsonNode validationErrors, String errorCategory, Long acceptedWorkflowId,
                              Long requestedBy, Long decidedBy, Instant decidedAt, String decisionComment,
                              Instant createdAt, AiCallDto aiCall) {
    }
}
