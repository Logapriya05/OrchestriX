package com.orchestrix.identity.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LoginThrottleTest {

    private final AtomicLong now = new AtomicLong(10_000_000);
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }
    };

    // 3 failures per account, 5 per IP, 60 s window
    private final LoginThrottle throttle = new LoginThrottle(3, 5, 60, clock);

    @Test
    void accountIsBlockedAfterTheLimitWhateverTheIpAndCaseOfTheEmail() {
        throttle.recordFailure("Alice@Example.com", "1.1.1.1");
        throttle.recordFailure("alice@example.com", "2.2.2.2");
        assertThat(throttle.blockedFor("alice@example.com", "3.3.3.3")).isEmpty();
        throttle.recordFailure(" alice@example.com ", "3.3.3.3");

        assertThat(throttle.blockedFor("ALICE@example.com", "9.9.9.9")).hasValue(60);
        assertThat(throttle.blockedFor("bob@example.com", "9.9.9.9")).isEmpty();
    }

    @Test
    void ipIsBlockedWhenSprayingManyAccounts() {
        for (int i = 0; i < 5; i++) {
            throttle.recordFailure("user" + i + "@example.com", "6.6.6.6");
        }
        assertThat(throttle.blockedFor("new@example.com", "6.6.6.6")).isPresent();
        assertThat(throttle.blockedFor("new@example.com", "7.7.7.7")).isEmpty();
    }

    @Test
    void successClearsTheAccountButNotTheIp() {
        for (int i = 0; i < 2; i++) {
            throttle.recordFailure("alice@example.com", "6.6.6.6");
        }
        for (int i = 0; i < 3; i++) {
            throttle.recordFailure("other" + i + "@example.com", "6.6.6.6");
        }
        throttle.recordSuccess("alice@example.com");

        assertThat(throttle.blockedFor("alice@example.com", "1.1.1.1")).isEmpty();
        assertThat(throttle.blockedFor("anyone@example.com", "6.6.6.6")).as("5 failures from this IP").isPresent();
    }

    @Test
    void blockLiftsWhenTheOldestFailureLeavesTheWindow() {
        for (int i = 0; i < 3; i++) {
            throttle.recordFailure("alice@example.com", "1.1.1.1");
            now.addAndGet(10_000);
        }
        // failures at t, t+10s, t+20s; now t+30s -> wait until t+60s
        assertThat(throttle.blockedFor("alice@example.com", "1.1.1.1")).hasValue(30);
        now.addAndGet(30_000);
        assertThat(throttle.blockedFor("alice@example.com", "1.1.1.1")).isEmpty();
    }
}
