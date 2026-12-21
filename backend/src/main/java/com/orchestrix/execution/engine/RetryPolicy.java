package com.orchestrix.execution.engine;

import com.orchestrix.common.config.OrchestrixProperties;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Bounded exponential backoff with "equal jitter": the delay before attempt n+1 is
 * half of min(max, base * 2^(n-1)) plus a random share of the other half. The jitter spreads
 * retries out so many failing tasks do not hammer a recovering provider at the same instant.
 * The attempt ceiling itself is enforced by TaskExecution.maxAttempts (and a DB CHECK).
 */
@Component
public class RetryPolicy {

    private final long baseMs;
    private final long maxMs;
    private final DoubleSupplier random;

    @Autowired
    public RetryPolicy(OrchestrixProperties properties) {
        this(properties.retry().baseDelayMs(), properties.retry().maxDelayMs(),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    RetryPolicy(long baseMs, long maxMs, DoubleSupplier random) {
        this.baseMs = baseMs;
        this.maxMs = maxMs;
        this.random = random;
    }

    /** @param failedAttempt the attempt number that just failed (1-based) */
    public Duration delayAfter(int failedAttempt) {
        int exponent = Math.min(Math.max(failedAttempt - 1, 0), 20); // cap to avoid overflow
        long exponential = Math.min(maxMs, baseMs * (1L << exponent));
        long half = exponential / 2;
        return Duration.ofMillis(half + (long) (random.getAsDouble() * (exponential - half)));
    }
}
