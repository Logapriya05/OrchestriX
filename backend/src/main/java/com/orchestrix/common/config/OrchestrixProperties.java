package com.orchestrix.common.config;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed view of the orchestrix.* settings in application.yml (all overridable by env vars). */
@ConfigurationProperties(prefix = "orchestrix")
public record OrchestrixProperties(Security security, Worker worker, Retry retry, Limits limits, Ai ai, Kafka kafka,
                                   Schedules schedules, Retention retention) {

    /** @param selfService whether people may register, create workspaces and manage members */
    public record Security(String jwtSecret, long tokenTtlMinutes, boolean selfService) {
    }

    /**
     * How long finished data is kept. See docs/data-retention.md.
     *
     * @param runs   finished runs with their inputs, outputs, approvals and timeline
     * @param events outbox events (once delivered) and inbox entries
     */
    public record Retention(Duration runs, Duration events) {

        public Retention {
            // Kafka keeps a message for 7 days by default. A shorter inbox could let a late duplicate through.
            if (runs == null || events == null || !runs.isPositive() || events.compareTo(Duration.ofDays(7)) < 0) {
                throw new IllegalArgumentException("orchestrix.retention: runs must be positive and events at least 7 days");
            }
        }
    }

    /**
     * @param concurrency     how many tasks this node runs at the same time
     * @param shutdownGraceMs how long shutdown waits for running tasks before giving up on them
     */
    public record Worker(boolean enabled, long pollIntervalMs, long leaseDurationMs, long recoveryIntervalMs,
                         int concurrency, long shutdownGraceMs) {

        public Worker {
            if (concurrency < 1 || concurrency > 64) {
                throw new IllegalArgumentException("orchestrix.worker.concurrency must be between 1 and 64");
            }
        }
    }

    /** @param maxPerWorkspace how many cron schedules one workspace may have */
    public record Schedules(long pollIntervalMs, int maxPerWorkspace) {
    }

    public record Retry(long baseDelayMs, long maxDelayMs) {
    }

    /**
     * @param executionTimeout how long a run may stay open in total, including time spent waiting for approvals
     * @param approvalTimeout  how long an approval request may stay unanswered
     * @param workflowChangesPerMinute new workflows and versions per workspace, on this node
     * @param runsPerMinute    runs started through the API per workspace, on this node
     */
    public record Limits(Duration executionTimeout, Duration approvalTimeout, int workflowChangesPerMinute,
                         int runsPerMinute) {

        public Limits {
            requirePositive("execution-timeout", executionTimeout);
            requirePositive("approval-timeout", approvalTimeout);
            if (workflowChangesPerMinute < 1 || runsPerMinute < 1) {
                throw new IllegalArgumentException("orchestrix.limits: the per-minute limits must be at least 1");
            }
        }

        private static void requirePositive(String name, Duration value) {
            if (value == null || !value.isPositive()) {
                throw new IllegalArgumentException("orchestrix.limits." + name + " must be a positive duration, e.g. 24h");
            }
        }
    }

    /**
     * @param provider           "fake" (default, deterministic, no network) or "anthropic"
     * @param rateLimitPerMinute AI proposal calls allowed per workspace per minute (on this node)
     * @param dailyBudgetUsd     estimated spend per workspace and UTC day after which calls are refused
     */
    public record Ai(long timeoutMs, String provider, int rateLimitPerMinute, BigDecimal dailyBudgetUsd,
                     Anthropic anthropic) {

        /**
         * Settings for the Anthropic adapter. The API key is never configured here: the SDK reads
         * ANTHROPIC_API_KEY (or an `ant auth login` profile) from the environment.
         *
         * @param inputUsdPerMtok  price used for the cost estimate, USD per million input tokens
         * @param outputUsdPerMtok price used for the cost estimate, USD per million output tokens
         */
        public record Anthropic(String model, long maxOutputTokens, String effort, boolean fallbacks,
                                BigDecimal inputUsdPerMtok, BigDecimal outputUsdPerMtok) {
        }
    }

    public record Kafka(boolean enabled, String topic, int partitions, long publishIntervalMs) {
    }
}
