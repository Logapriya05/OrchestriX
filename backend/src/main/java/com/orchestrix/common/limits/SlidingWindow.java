package com.orchestrix.common.limits;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Counts calls per key over the last minute, in memory on this node. At most once a minute, a call
 * also removes the keys whose calls have all expired, so the map does not keep every key ever seen.
 * Assumes a clock that rarely moves backwards: if it does, records and the cleanup last longer by that much.
 */
public class SlidingWindow {

    private static final long WINDOW_MS = 60_000;

    private final Clock clock;
    private final Map<String, Deque<Long>> calls = new HashMap<>();
    private long nextSweepAt;

    public SlidingWindow(Clock clock) {
        this.clock = clock;
    }

    /**
     * Records a call and returns 0, or returns how many milliseconds to wait if the key is at its limit.
     * Synchronized as a whole: otherwise a sweep could remove a key's queue while another thread adds
     * its call to it, and that call would not be counted.
     */
    public synchronized long tryAcquire(String key, int limitPerMinute) {
        long now = clock.millis();
        removeExpiredKeys(now);
        Deque<Long> window = calls.computeIfAbsent(key, k -> new ArrayDeque<>());
        prune(window, now);
        if (window.size() >= limitPerMinute) {
            return window.peekFirst() + WINDOW_MS - now;
        }
        window.addLast(now);
        return 0;
    }

    /** For tests. */
    synchronized int trackedKeys() {
        return calls.size();
    }

    private void removeExpiredKeys(long now) {
        if (now < nextSweepAt) {
            return;
        }
        nextSweepAt = now + WINDOW_MS;
        calls.values().removeIf(window -> {
            prune(window, now);
            return window.isEmpty();
        });
    }

    private static void prune(Deque<Long> window, long now) {
        while (!window.isEmpty() && window.peekFirst() <= now - WINDOW_MS) {
            window.pollFirst();
        }
    }
}
