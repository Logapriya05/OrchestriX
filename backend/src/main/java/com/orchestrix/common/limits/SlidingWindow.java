package com.orchestrix.common.limits;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Counts calls per key over the last minute, in memory on this node. */
public class SlidingWindow {

    private static final long WINDOW_MS = 60_000;

    private final Clock clock;
    private final Map<String, Deque<Long>> calls = new ConcurrentHashMap<>();

    public SlidingWindow(Clock clock) {
        this.clock = clock;
    }

    /** Records a call and returns 0, or returns how many milliseconds to wait if the key is at its limit. */
    public long tryAcquire(String key, int limitPerMinute) {
        long now = clock.millis();
        Deque<Long> window = calls.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= now - WINDOW_MS) {
                window.pollFirst();
            }
            if (window.size() >= limitPerMinute) {
                return window.peekFirst() + WINDOW_MS - now;
            }
            window.addLast(now);
            return 0;
        }
    }
}
