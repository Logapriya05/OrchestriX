package com.orchestrix.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed view of the orchestrix.* settings in application.yml (all overridable by env vars). */
@ConfigurationProperties(prefix = "orchestrix")
public record OrchestrixProperties(Security security, Worker worker, Retry retry, Ai ai, Kafka kafka) {

    public record Security(String jwtSecret, long tokenTtlMinutes) {
    }

    public record Worker(boolean enabled, long pollIntervalMs, long leaseDurationMs, long recoveryIntervalMs) {
    }

    public record Retry(long baseDelayMs, long maxDelayMs) {
    }

    public record Ai(long timeoutMs) {
    }

    public record Kafka(boolean enabled, String topic, int partitions, long publishIntervalMs) {
    }
}
