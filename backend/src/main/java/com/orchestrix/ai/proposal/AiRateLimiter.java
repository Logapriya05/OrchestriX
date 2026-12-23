package com.orchestrix.ai.proposal;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.limits.SlidingWindow;
import java.time.Clock;
import org.springframework.stereotype.Component;

/**
 * Sliding one-minute window of AI calls per workspace, kept in memory on this node. It caps
 * spend and protects the provider quota from one noisy workspace. With several nodes the
 * effective limit is per node (documented in known-limitations).
 */
@Component
public class AiRateLimiter {

    private final int limit;
    private final SlidingWindow window;

    public AiRateLimiter(OrchestrixProperties properties, Clock clock) {
        this.limit = properties.ai().rateLimitPerMinute();
        this.window = new SlidingWindow(clock);
    }

    /** Records a call and returns true if the workspace is still under its limit. */
    public boolean tryAcquire(long workspaceId) {
        return window.tryAcquire(String.valueOf(workspaceId), limit) == 0;
    }
}
