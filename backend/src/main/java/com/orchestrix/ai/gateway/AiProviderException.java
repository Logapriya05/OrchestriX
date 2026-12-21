package com.orchestrix.ai.gateway;

/** Provider failures, categorized so they can be recorded and handled consistently. */
public class AiProviderException extends Exception {

    public enum Category { TIMEOUT, PROVIDER_ERROR, RATE_LIMITED, REFUSED, NOT_CONFIGURED }

    private final Category category;

    public AiProviderException(Category category, String message) {
        super(message);
        this.category = category;
    }

    public Category getCategory() {
        return category;
    }
}
