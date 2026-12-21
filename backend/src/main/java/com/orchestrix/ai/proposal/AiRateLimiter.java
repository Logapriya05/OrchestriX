package com.orchestrix.ai.proposal;

import com.orchestrix.common.config.OrchestrixProperties;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Sliding one-minute window of AI calls per workspace, kept in memory on this node. It caps
 * spend and protects the provider quota from one noisy workspace. With several nodes the
 * effective limit is per node (documented in known-limitations).
 */
@Component
public class AiRateLimiter {

    private static final long WINDOW_MS = 60_000;

    private final int limit;
    private final Clock clock;
    private final Map<Long, Deque<Long>> calls = new ConcurrentHashMap<>();

    public AiRateLimiter(OrchestrixProperties properties, Clock clock) {
        this.limit = properties.ai().rateLimitPerMinute();
        this.clock = clock;
    }

    /** Records a call and returns true if the workspace is still under its limit. */
    public boolean tryAcquire(long workspaceId) {
        long now = clock.millis();
        Deque<Long> window = calls.computeIfAbsent(workspaceId, id -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= now - WINDOW_MS) {
                window.pollFirst();
            }
            if (window.size() >= limit) {
                return false;
            }
            window.addLast(now);
            return true;
        }
    }
}
