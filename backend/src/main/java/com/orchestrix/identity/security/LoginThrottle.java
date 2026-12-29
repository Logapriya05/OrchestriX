package com.orchestrix.identity.security;

import com.orchestrix.identity.domain.EmailAddress;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Slows down password guessing. Failed logins are counted in a sliding window per account (email)
 * and per client IP; once either reaches its limit, further attempts are refused with 429 until the
 * oldest failure leaves the window, without checking the password at all. A successful login clears
 * the account's counter (not the IP's, so one known password cannot reset a spraying attack).
 * An attempt counts as failed until it succeeds: checking the password takes a while, and requests
 * sent at the same moment would otherwise all pass before the first failure is recorded.
 *
 * In memory on this node: a restart resets it and several nodes each keep their own counts.
 * At most once per window, an attempt also removes the accounts and IPs whose failures have all
 * expired, so the map does not keep every address ever seen.
 * Assumes a clock that rarely moves backwards: if it does, blocks and the cleanup last longer by that much.
 */
@Component
public class LoginThrottle {

    private final int maxPerAccount;
    private final int maxPerIp;
    private final long windowMs;
    private final Clock clock;
    private final Map<String, Deque<Long>> failures = new HashMap<>();
    private long nextSweepAt;

    public LoginThrottle(@Value("${orchestrix.security.login.max-failures-per-account:5}") int maxPerAccount,
                         @Value("${orchestrix.security.login.max-failures-per-ip:20}") int maxPerIp,
                         @Value("${orchestrix.security.login.window-seconds:900}") long windowSeconds,
                         Clock clock) {
        this.maxPerAccount = maxPerAccount;
        this.maxPerIp = maxPerIp;
        this.windowMs = windowSeconds * 1000;
        this.clock = clock;
    }

    /** Counts an attempt and returns empty, or returns the seconds until another one is allowed. */
    public synchronized OptionalLong tryStart(String email, String ip) {
        long now = clock.millis();
        removeExpiredKeys(now);
        long wait = Math.max(waitMs(accountKey(email), maxPerAccount, now), waitMs(ipKey(ip), maxPerIp, now));
        if (wait > 0) {
            return OptionalLong.of((wait + 999) / 1000);
        }
        failures.computeIfAbsent(accountKey(email), k -> new ArrayDeque<>()).addLast(now);
        failures.computeIfAbsent(ipKey(ip), k -> new ArrayDeque<>()).addLast(now);
        return OptionalLong.empty();
    }

    public synchronized void recordSuccess(String email, String ip) {
        failures.remove(accountKey(email));
        Deque<Long> fromIp = failures.get(ipKey(ip));
        if (fromIp != null) {
            fromIp.pollLast(); // this attempt was not a failure after all
            if (fromIp.isEmpty()) {
                failures.remove(ipKey(ip));
            }
        }
    }

    /** For tests. */
    synchronized int trackedKeys() {
        return failures.size();
    }

    private void removeExpiredKeys(long now) {
        if (now < nextSweepAt) {
            return;
        }
        nextSweepAt = now + windowMs;
        failures.values().removeIf(window -> {
            prune(window, now);
            return window.isEmpty();
        });
    }

    private long waitMs(String key, int limit, long now) {
        Deque<Long> window = failures.get(key);
        if (window == null) {
            return 0;
        }
        prune(window, now);
        return window.size() < limit ? 0 : window.peekFirst() + windowMs - now;
    }

    private void prune(Deque<Long> window, long now) {
        while (!window.isEmpty() && window.peekFirst() <= now - windowMs) {
            window.pollFirst();
        }
    }

    private static String accountKey(String email) {
        return "a:" + EmailAddress.canonical(email);
    }

    private static String ipKey(String ip) {
        return "i:" + ip;
    }
}
