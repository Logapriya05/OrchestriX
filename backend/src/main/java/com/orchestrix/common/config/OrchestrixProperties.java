package com.orchestrix.common.config;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed view of the orchestrix.* settings in application.yml (all overridable by env vars). */
@ConfigurationProperties(prefix = "orchestrix")
public record OrchestrixProperties(Security security, Worker worker, Retry retry, Limits limits, Ai ai, Kafka kafka,
                                   Schedules schedules) {

    public record Security(String jwtSecret, long tokenTtlMinutes) {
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
     */
    public record Limits(Duration executionTimeout, Duration approvalTimeout) {

        public Limits {
            requirePositive("execution-timeout", executionTimeout);
            requirePositive("approval-timeout", approvalTimeout);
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
     */
    public record Ai(long timeoutMs, String provider, int rateLimitPerMinute, Anthropic anthropic) {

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
