package com.orchestrix.ai.gateway;

import java.math.BigDecimal;

/**
 * Provider-neutral boundary to a language model. Implementations (adapters) hide all
 * provider-specific request/response code. The rest of the system only sees raw text back
 * and treats it as untrusted input.
 */
public interface AiGateway {

    String providerName();

    String modelName();

    AiCompletion complete(AiPrompt prompt) throws AiProviderException;

    /** The most one call can cost. Used when a call times out: it may still be billed, but nobody knows how much. */
    BigDecimal maxCostUsd(AiPrompt prompt);
}
