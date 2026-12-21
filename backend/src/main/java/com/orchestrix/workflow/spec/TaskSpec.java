package com.orchestrix.workflow.spec;

import java.util.List;
import java.util.Map;

/**
 * One node of the workflow DAG, exactly as it appears in the workflow JSON.
 *
 * @param id               unique key inside the workflow (lowercase, digits, '-' or '_')
 * @param type             allowlisted tool name, e.g. "text.transform"
 * @param params           tool parameters, validated by the tool's server-side schema
 * @param dependsOn        ids of tasks that must SUCCEED before this one becomes ready
 * @param requiresApproval add a human approval gate even if the tool does not require one
 * @param maxAttempts      total attempts including the first (1-5, default 3)
 */
public record TaskSpec(
        String id,
        String type,
        Map<String, Object> params,
        List<String> dependsOn,
        Boolean requiresApproval,
        Integer maxAttempts) {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;

    public List<String> dependsOnOrEmpty() {
        return dependsOn == null ? List.of() : dependsOn;
    }

    public Map<String, Object> paramsOrEmpty() {
        return params == null ? Map.of() : params;
    }

    public boolean approvalFlag() {
        return Boolean.TRUE.equals(requiresApproval);
    }

    public int maxAttemptsOrDefault() {
        return maxAttempts == null ? DEFAULT_MAX_ATTEMPTS : maxAttempts;
    }
}
