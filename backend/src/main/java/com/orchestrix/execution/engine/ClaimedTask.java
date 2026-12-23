package com.orchestrix.execution.engine;

import java.util.Map;

/**
 * What a worker holds after a successful claim. (workerId, attempt) is the fencing token: the
 * result is only accepted if the task is still RUNNING under this worker and this attempt.
 */
public record ClaimedTask(
        Long taskId,
        Long executionId,
        Long workspaceId,
        Long requestedBy,
        String taskKey,
        String taskType,
        Map<String, Object> params,
        Map<String, Map<String, Object>> upstreamOutputs,
        int attempt,
        String workerId,
        String traceParent) {
}
