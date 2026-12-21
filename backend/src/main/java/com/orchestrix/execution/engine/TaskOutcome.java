package com.orchestrix.execution.engine;

/** Result of running a handler, produced outside any transaction and applied by ExecutionEngine. */
public sealed interface TaskOutcome {

    record Success(String outputJson) implements TaskOutcome {
    }

    record Failure(boolean retryable, String category, String message) implements TaskOutcome {
    }
}
