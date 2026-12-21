package com.orchestrix.ai.proposal;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Circuit breaker for the AI provider. After enough timeouts / provider errors in the recent window
 * it opens and proposals fail fast with CIRCUIT_OPEN (recorded like any other failure) instead of
 * each request waiting for the full timeout. After the wait it lets a few trial calls through.
 * State and call counts are exported as resilience4j_circuitbreaker_* metrics.
 */
@Component
public class AiCircuitBreaker {

    private static final Set<String> PROVIDER_FAILURES = Set.of("TIMEOUT", "PROVIDER_ERROR", "RATE_LIMITED");

    private final CircuitBreaker breaker;

    public AiCircuitBreaker(MeterRegistry meterRegistry,
                            @Value("${orchestrix.ai.circuit.failure-rate-percent:50}") float failureRate,
                            @Value("${orchestrix.ai.circuit.minimum-calls:5}") int minimumCalls,
                            @Value("${orchestrix.ai.circuit.open-seconds:30}") long openSeconds) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(minimumCalls)
                .failureRateThreshold(failureRate)
                .waitDurationInOpenState(Duration.ofSeconds(openSeconds))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(config);
        this.breaker = registry.circuitBreaker("ai-provider");
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
    }

    public CircuitBreaker get() {
        return breaker;
    }

    /** A refusal, invalid output or missing credentials say nothing about provider health. */
    static boolean countsAsProviderFailure(String category) {
        return PROVIDER_FAILURES.contains(category);
    }
}
