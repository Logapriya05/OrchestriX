package com.orchestrix.ai.gateway;

public record AiCompletion(String text, int inputTokens, int outputTokens) {
}
