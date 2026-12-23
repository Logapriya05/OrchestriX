package com.orchestrix.execution.engine;

import java.time.Duration;

/** Result of running a handler, produced outside any transaction and applied by ExecutionEngine. */
public sealed interface TaskOutcome {

    record Success(String outputJson) implements TaskOutcome {
    }

    /** @param retryNoSoonerThan shortest wait before the next attempt, on top of the normal backoff */
    record Failure(boolean retryable, String category, String message, Duration retryNoSoonerThan) implements TaskOutcome {

        public Failure(boolean retryable, String category, String message) {
            this(retryable, category, message, Duration.ZERO);
        }
    }
}
