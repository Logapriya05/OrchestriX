package com.orchestrix.tool;

import com.orchestrix.identity.domain.WorkspaceRole;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Static description of one allowlisted tool.
 *
 * @param requiredRole     minimum workspace role of the user who starts the execution
 * @param requiresApproval every task of this type waits for a human approval before it can run
 * @param timeout          the worker abandons the handler after this long (treated as retryable)
 * @param idempotent       safe to run again with the same input (retries and lease recovery rely on this)
 * @param rateLimitPerMinute calls per workspace per minute on one node; 0 means no limit
 * @param outputs          the result's fields; the worker rejects a result that does not match
 * @param parameters       parameter name -> human description, shown in the UI and given to the AI prompt
 * @param credentials      secrets the tool needs: name -> environment variable that sets it (see ToolCredentials)
 * @param audit            what the audit trail records about each call
 */
public record ToolDefinition(
        String name,
        int version,
        String description,
        WorkspaceRole requiredRole,
        boolean requiresApproval,
        Duration timeout,
        boolean idempotent,
        int rateLimitPerMinute,
        Map<String, ToolOutput> outputs,
        Map<String, String> parameters,
        Map<String, String> credentials,
        ToolAudit audit) {

    private static final int MAX_AUDITED_CHARS = 200;

    public ToolDefinition {
        if (!outputs.containsKey("result") || !outputs.get("result").required()) {
            throw new IllegalArgumentException(name + ": a tool must declare a required 'result' output");
        }
        if (!parameters.keySet().containsAll(audit.params()) || !outputs.keySet().containsAll(audit.outputs())) {
            throw new IllegalArgumentException(name + ": only declared parameters and outputs can be audited");
        }
    }

    /** What is wrong with a result, naming fields but never repeating their values. Empty means it is valid. */
    public List<String> outputErrors(Map<String, Object> output) {
        List<String> errors = new ArrayList<>();
        outputs.forEach((field, rule) -> {
            Object value = output.get(field);
            if (value == null) {
                if (rule.required() || output.containsKey(field)) {
                    errors.add("'" + field + "' is missing");
                }
            } else if (!rule.type().accepts(value)) {
                errors.add("'" + field + "' must be " + rule.type().name().toLowerCase().replace('_', ' '));
            }
        });
        output.keySet().stream().filter(field -> !outputs.containsKey(field))
                .forEach(field -> errors.add("'" + field + "' is not declared"));
        return errors;
    }

    public Map<String, Object> auditOfCall(Map<String, Object> params) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("tool", name);
        details.put("toolVersion", version);
        details.putAll(pick("param.", audit.params(), params));
        return details;
    }

    public Map<String, Object> auditOfResult(Map<String, Object> output) {
        return pick("output.", audit.outputs(), output);
    }

    private static Map<String, Object> pick(String prefix, Set<String> names, Map<String, Object> values) {
        Map<String, Object> picked = new LinkedHashMap<>();
        names.stream().sorted().filter(name -> values.get(name) != null).forEach(name -> {
            String text = values.get(name).toString();
            picked.put(prefix + name, text.length() <= MAX_AUDITED_CHARS ? text : text.substring(0, MAX_AUDITED_CHARS));
        });
        return picked;
    }
}
