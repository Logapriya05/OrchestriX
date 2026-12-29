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

    /** The estimated highest price of one call. Reserved before the call, and kept if nobody knows what was billed. */
    BigDecimal maxCostUsd(AiPrompt prompt);
}
