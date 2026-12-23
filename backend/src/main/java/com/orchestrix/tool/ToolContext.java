package com.orchestrix.tool;

import java.util.Map;

/**
 * Everything a handler gets to see: its own validated parameters, the outputs of the tasks it
 * depends on, and a stable idempotency key ("execution:taskKey") to pass to external providers, and the secrets this
 * tool declared.
 */
public record ToolContext(
        long taskExecutionId,
        String idempotencyKey,
        int attempt,
        Map<String, Object> params,
        Map<String, Map<String, Object>> upstreamOutputs,
        Map<String, String> credentials) {

    public static final String INPUT_FROM = "inputFrom";

    /** The "result" value of the upstream task named by the inputFrom parameter, if any. */
    public Object upstreamResult() {
        Object from = params.get(INPUT_FROM);
        if (from == null) {
            return null;
        }
        Map<String, Object> output = upstreamOutputs.get(from.toString());
        return output == null ? null : output.get("result");
    }

    /** Leaves inputs and secrets out, so logging the context cannot leak them. */
    @Override
    public String toString() {
        return "ToolContext[task=" + taskExecutionId + ", attempt=" + attempt + "]";
    }
}
