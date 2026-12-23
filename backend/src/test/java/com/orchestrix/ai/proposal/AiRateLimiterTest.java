package com.orchestrix.ai.proposal;

import static org.assertj.core.api.Assertions.assertThat;

import com.orchestrix.common.config.OrchestrixProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class AiRateLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }
    };

    private AiRateLimiter limiter(int perMinute) {
        var ai = new OrchestrixProperties.Ai(1000, "fake", perMinute, null, null);
        return new AiRateLimiter(new OrchestrixProperties(null, null, null, null, ai, null, null, null), clock);
    }

    @Test
    void allowsUpToTheLimitPerWorkspaceThenRefuses() {
        AiRateLimiter limiter = limiter(2);
        assertThat(limiter.tryAcquire(1)).isTrue();
        assertThat(limiter.tryAcquire(1)).isTrue();
        assertThat(limiter.tryAcquire(1)).isFalse();
        assertThat(limiter.tryAcquire(2)).as("other workspaces are not affected").isTrue();
    }

    @Test
    void windowSlidesAfterOneMinute() {
        AiRateLimiter limiter = limiter(1);
        assertThat(limiter.tryAcquire(1)).isTrue();
        now.addAndGet(59_999);
        assertThat(limiter.tryAcquire(1)).isFalse();
        now.addAndGet(1);
        assertThat(limiter.tryAcquire(1)).isTrue();
    }
}
