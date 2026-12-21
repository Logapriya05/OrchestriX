package com.orchestrix.ai.proposal;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

/** One row per model call: provider, model, prompt version, tokens, latency, cost and outcome. */
@Entity
@Table(name = "ai_requests")
public class AiRequestLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "workspace_id", nullable = false)
    private Long workspaceId;

    @Column(name = "requested_by", nullable = false)
    private Long requestedBy;

    @Column(nullable = false)
    private String provider;

    @Column(nullable = false)
    private String model;

    @Column(name = "prompt_version", nullable = false)
    private String promptVersion;

    @Column(name = "input_tokens")
    private Integer inputTokens;

    @Column(name = "output_tokens")
    private Integer outputTokens;

    @Column(name = "latency_ms", nullable = false)
    private long latencyMs;

    @Column(name = "estimated_cost", nullable = false)
    private BigDecimal estimatedCost;

    @Column(nullable = false)
    private String status;

    @Column(name = "error_category")
    private String errorCategory;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected AiRequestLog() {
    }

    public AiRequestLog(Long workspaceId, Long requestedBy, String provider, String model, String promptVersion,
                        Integer inputTokens, Integer outputTokens, long latencyMs, BigDecimal estimatedCost,
                        String errorCategory, Instant createdAt) {
        this.workspaceId = workspaceId;
        this.requestedBy = requestedBy;
        this.provider = provider;
        this.model = model;
        this.promptVersion = promptVersion;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.latencyMs = latencyMs;
        this.estimatedCost = estimatedCost;
        this.status = errorCategory == null ? "SUCCESS" : "ERROR";
        this.errorCategory = errorCategory;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public String getProvider() {
        return provider;
    }

    public String getModel() {
        return model;
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public Integer getInputTokens() {
        return inputTokens;
    }

    public Integer getOutputTokens() {
        return outputTokens;
    }

    public long getLatencyMs() {
        return latencyMs;
    }

    public BigDecimal getEstimatedCost() {
        return estimatedCost;
    }

    public String getStatus() {
        return status;
    }

    public String getErrorCategory() {
        return errorCategory;
    }
}
