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
        throttle.tryStart("Alice@Example.com", "1.1.1.1");
        throttle.tryStart("alice@example.com", "2.2.2.2");
        assertThat(throttle.tryStart("alice@example.com", "3.3.3.3")).isEmpty();
        throttle.tryStart(" alice@example.com ", "3.3.3.3");

        assertThat(throttle.tryStart("ALICE@example.com", "9.9.9.9")).hasValue(60);
        assertThat(throttle.tryStart("bob@example.com", "9.9.9.9")).isEmpty();
    }

    @Test
    void ipIsBlockedWhenSprayingManyAccounts() {
        for (int i = 0; i < 5; i++) {
            throttle.tryStart("user" + i + "@example.com", "6.6.6.6");
        }
        assertThat(throttle.tryStart("new@example.com", "6.6.6.6")).isPresent();
        assertThat(throttle.tryStart("new@example.com", "7.7.7.7")).isEmpty();
    }

    @Test
    void successClearsTheAccountButNotTheIp() {
        for (int i = 0; i < 2; i++) {
            throttle.tryStart("alice@example.com", "6.6.6.6");
        }
        for (int i = 0; i < 2; i++) {
            throttle.tryStart("other" + i + "@example.com", "6.6.6.6");
        }
        throttle.tryStart("alice@example.com", "6.6.6.6");
        throttle.recordSuccess("alice@example.com", "6.6.6.6");

        assertThat(throttle.tryStart("alice@example.com", "1.1.1.1")).isEmpty();
        assertThat(throttle.tryStart("anyone@example.com", "6.6.6.6")).as("4 failures from this IP").isEmpty();
        assertThat(throttle.tryStart("anyone@example.com", "6.6.6.6")).as("5 failures from this IP").isPresent();
    }

    @Test
    void blockLiftsWhenTheOldestFailureLeavesTheWindow() {
        for (int i = 0; i < 3; i++) {
            throttle.tryStart("alice@example.com", "1.1.1.1");
            now.addAndGet(10_000);
        }
        // failures at t, t+10s, t+20s; now t+30s -> wait until t+60s
        assertThat(throttle.tryStart("alice@example.com", "1.1.1.1")).hasValue(30);
        now.addAndGet(30_000);
        assertThat(throttle.tryStart("alice@example.com", "1.1.1.1")).isEmpty();
    }

    @Test
    void expiredAccountsAndIpsAreRemoved() {
        for (int i = 0; i < 10_000; i++) {
            throttle.tryStart("user" + i + "@example.com", "ip-" + i);
        }
        assertThat(throttle.trackedKeys()).isEqualTo(20_000);

        now.addAndGet(60_000);
        throttle.tryStart("alice@example.com", "1.1.1.1");
        assertThat(throttle.trackedKeys()).as("only alice and her IP").isEqualTo(2);
    }

    @Test
    void cleanupDoesNotLiftABlockThatIsStillActive() {
        throttle.tryStart("old@example.com", "8.8.8.8");
        now.addAndGet(50_000);
        for (int i = 0; i < 3; i++) {
            throttle.tryStart("alice@example.com", "1.1.1.1");
        }
        now.addAndGet(10_000);

        // This attempt runs the cleanup: the first account has expired, alice's block has 50 s left.
        assertThat(throttle.tryStart("alice@example.com", "2.2.2.2")).hasValue(50);
        assertThat(throttle.trackedKeys()).as("alice and her IP").isEqualTo(2);
    }

    @Test
    void aClockThatMovesBackKeepsTheBlockAndOnlyDelaysTheCleanup() {
        for (int i = 0; i < 3; i++) {
            throttle.tryStart("alice@example.com", "1.1.1.1");
        }
        now.addAndGet(-600_000);
        assertThat(throttle.tryStart("alice@example.com", "2.2.2.2")).as("10 minutes longer").hasValue(660);

        now.addAndGet(660_000);
        assertThat(throttle.tryStart("bob@example.com", "3.3.3.3")).isEmpty();
        assertThat(throttle.trackedKeys()).as("only bob and that IP").isEqualTo(2);
    }

    @Test
    void theLimitHoldsAtTheEndOfTheClockRange() {
        now.set(Long.MAX_VALUE - 1_000);
        for (int i = 0; i < 3; i++) {
            throttle.tryStart("alice@example.com", "1.1.1.1");
        }
        assertThat(throttle.tryStart("alice@example.com", "1.1.1.1")).hasValue(60);
    }

    @Test
    void aSuccessfulSignInLeavesNothingBehind() {
        throttle.tryStart("alice@example.com", "1.1.1.1");
        throttle.recordSuccess("alice@example.com", "1.1.1.1");
        assertThat(throttle.trackedKeys()).isZero();
    }
}
