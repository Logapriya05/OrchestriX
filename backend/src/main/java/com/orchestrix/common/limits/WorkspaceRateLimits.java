package com.orchestrix.common.limits;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.config.OrchestrixProperties;
import java.time.Clock;
import org.springframework.stereotype.Component;

/**
 * Stops one workspace from flooding the shared database and workers. Each node counts on its own
 * and a restart clears the counts. AI calls have their own, much lower limit (AiRateLimiter).
 */
@Component
public class WorkspaceRateLimits {

    private final SlidingWindow window;
    private final OrchestrixProperties.Limits limits;

    public WorkspaceRateLimits(OrchestrixProperties properties, Clock clock) {
        this.window = new SlidingWindow(clock);
        this.limits = properties.limits();
    }

    /** New workflows and new versions count together. */
    public void workflowChange(long workspaceId) {
        check("workflow:" + workspaceId, limits.workflowChangesPerMinute(), "workflow changes");
    }

    /** Checks, publishing and schedule edits: they write audit rows too. Counted apart, so they do not use up the limit above. */
    public void otherChange(long workspaceId) {
        check("other:" + workspaceId, limits.workflowChangesPerMinute(), "checks, publications and schedule changes");
    }

    public void runStart(long workspaceId) {
        check("run:" + workspaceId, limits.runsPerMinute(), "runs");
    }

    /** Milliseconds to wait before this workspace may use the tool again, or 0 to go ahead. */
    public long toolCall(long workspaceId, String tool, int limitPerMinute) {
        return limitPerMinute == 0 ? 0 : window.tryAcquire("tool:" + tool + ":" + workspaceId, limitPerMinute);
    }

    private void check(String key, int limit, String what) {
        long waitMs = window.tryAcquire(key, limit);
        if (waitMs > 0) {
            throw ApiException.tooManyRequests("This workspace reached its limit of " + limit + " " + what + " per minute")
                    .retryAfter((waitMs + 999) / 1000);
        }
    }
}
