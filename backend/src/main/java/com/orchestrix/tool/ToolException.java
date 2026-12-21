package com.orchestrix.tool;

/**
 * A handler failure. Retryable failures (timeouts, provider unavailable) go through the retry
 * policy; permanent ones (bad input, authorization) fail the task immediately, because
 * retrying them cannot succeed.
 */
public class ToolException extends Exception {

    private final boolean retryable;
    private final String category;

    private ToolException(String category, String message, boolean retryable) {
        super(message);
        this.category = category;
        this.retryable = retryable;
    }

    public static ToolException retryable(String category, String message) {
        return new ToolException(category, message, true);
    }

    public static ToolException permanent(String category, String message) {
        return new ToolException(category, message, false);
    }

    public boolean isRetryable() {
        return retryable;
    }

    public String getCategory() {
        return category;
    }
}
