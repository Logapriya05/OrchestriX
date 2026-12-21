package com.orchestrix.ai.gateway;

import java.math.BigDecimal;

/**
 * @param servedModel      the model that actually answered (can differ from the configured one when a
 *                         provider-side fallback is used)
 * @param estimatedCostUsd from token counts and configured prices; zero for the fake provider
 */
public record AiCompletion(String text, int inputTokens, int outputTokens, String servedModel,
                           BigDecimal estimatedCostUsd) {
}
