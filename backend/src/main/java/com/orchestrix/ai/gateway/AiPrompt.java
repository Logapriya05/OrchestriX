package com.orchestrix.ai.gateway;

/**
 * @param promptVersion identifies the template, recorded with every request for later evaluation
 * @param system        fixed instructions (our text)
 * @param userContent   the user's goal, passed as delimited data, never merged into the instructions
 */
public record AiPrompt(String promptVersion, String system, String userContent) {
}
