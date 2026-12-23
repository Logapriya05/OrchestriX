package com.orchestrix.tool;

import com.orchestrix.identity.domain.WorkspaceRole;
import java.time.Duration;
import java.util.Map;

/**
 * Static description of one allowlisted tool.
 *
 * @param requiredRole     minimum workspace role of the user who starts the execution
 * @param requiresApproval every task of this type waits for a human approval before it can run
 * @param timeout          the worker abandons the handler after this long (treated as retryable)
 * @param idempotent       safe to run again with the same input (retries and lease recovery rely on this)
 * @param rateLimitPerMinute calls per workspace per minute on one node; 0 means no limit
 * @param outputs          output name -> description. The worker rejects a result without "result" or with other names
 * @param parameters       parameter name -> human description, shown in the UI and given to the AI prompt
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
        Map<String, String> outputs,
        Map<String, String> parameters) {
}
