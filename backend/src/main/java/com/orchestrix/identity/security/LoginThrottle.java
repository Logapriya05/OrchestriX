package com.orchestrix.identity.security;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Slows down password guessing. Failed logins are counted in a sliding window per account (email)
 * and per client IP; once either reaches its limit, further attempts are refused with 429 until the
 * oldest failure leaves the window, without checking the password at all. A successful login clears
 * the account's counter (not the IP's, so one known password cannot reset a spraying attack).
 *
 * In memory on this node: a restart resets it and several nodes each keep their own counts.
 */
@Component
public class LoginThrottle {

    private final int maxPerAccount;
    private final int maxPerIp;
    private final long windowMs;
    private final Clock clock;
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    public LoginThrottle(@Value("${orchestrix.security.login.max-failures-per-account:5}") int maxPerAccount,
                         @Value("${orchestrix.security.login.max-failures-per-ip:20}") int maxPerIp,
                         @Value("${orchestrix.security.login.window-seconds:900}") long windowSeconds,
                         Clock clock) {
        this.maxPerAccount = maxPerAccount;
        this.maxPerIp = maxPerIp;
        this.windowMs = windowSeconds * 1000;
        this.clock = clock;
    }

    /** Seconds until another attempt is allowed, or empty if the attempt may go ahead. */
    public OptionalLong blockedFor(String email, String ip) {
        long now = clock.millis();
        long wait = Math.max(waitMs(accountKey(email), maxPerAccount, now), waitMs(ipKey(ip), maxPerIp, now));
        return wait > 0 ? OptionalLong.of((wait + 999) / 1000) : OptionalLong.empty();
    }

    public void recordFailure(String email, String ip) {
        long now = clock.millis();
        add(accountKey(email), now);
        add(ipKey(ip), now);
    }

    public void recordSuccess(String email) {
        failures.remove(accountKey(email));
    }

    private long waitMs(String key, int limit, long now) {
        Deque<Long> window = failures.get(key);
        if (window == null) {
            return 0;
        }
        synchronized (window) {
            prune(window, now);
            if (window.size() < limit) {
                return 0;
            }
            return window.peekFirst() + windowMs - now;
        }
    }

    private void add(String key, long now) {
        Deque<Long> window = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (window) {
            prune(window, now);
            window.addLast(now);
        }
    }

    private void prune(Deque<Long> window, long now) {
        while (!window.isEmpty() && window.peekFirst() <= now - windowMs) {
            window.pollFirst();
        }
    }

    private static String accountKey(String email) {
        return "a:" + email.trim().toLowerCase(Locale.ROOT);
    }

    private static String ipKey(String ip) {
        return "i:" + ip;
    }
}
