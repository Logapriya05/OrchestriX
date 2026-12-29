package com.orchestrix.ai.proposal;

import com.orchestrix.ai.gateway.AiCompletion;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

/** One row per model call: provider, model, prompt version, tokens, latency, cost and outcome. PENDING while it runs. */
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

    /** A call that is about to start, at the most it can cost. Its real values follow in {@link #settle}. */
    static AiRequestLog reservation(Long workspaceId, Long requestedBy, String provider, String model,
                                    String promptVersion, BigDecimal highestCost, Instant createdAt) {
        AiRequestLog call = new AiRequestLog();
        call.workspaceId = workspaceId;
        call.requestedBy = requestedBy;
        call.provider = provider;
        call.model = model;
        call.promptVersion = promptVersion;
        call.estimatedCost = highestCost;
        call.status = "PENDING";
        call.createdAt = createdAt;
        return call;
    }

    /**
     * Once only. The creation time stays, so a call counts for the day on which it was reserved.
     *
     * @param completion    the answer, or null if there is none
     * @param errorCategory why there is no answer, or null
     */
    void settle(AiCompletion completion, String errorCategory, BigDecimal cost, long latencyMs) {
        if (!"PENDING".equals(status)) {
            throw new IllegalStateException("AI request " + id + " is already settled: " + status);
        }
        if (completion != null) {
            this.inputTokens = completion.inputTokens();
            this.outputTokens = completion.outputTokens();
            if (completion.servedModel() != null) {
                this.model = completion.servedModel();
            }
        }
        this.latencyMs = latencyMs;
        this.estimatedCost = cost;
        this.status = errorCategory == null ? "SUCCESS" : "ERROR";
        this.errorCategory = errorCategory;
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
