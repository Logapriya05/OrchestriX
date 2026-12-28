package com.orchestrix.common.limits;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class SlidingWindowTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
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

    private final SlidingWindow window = new SlidingWindow(clock);

    @Test
    void expiredKeysAreRemoved() {
        for (int i = 0; i < 10_000; i++) {
            window.tryAcquire("ip-" + i, 5);
        }
        assertThat(window.trackedKeys()).isEqualTo(10_000);

        now.addAndGet(60_000);
        window.tryAcquire("new", 5);
        assertThat(window.trackedKeys()).isEqualTo(1);
    }

    @Test
    void theMapStaysBoundedWhenNewKeysKeepArriving() {
        int most = 0;
        for (int i = 0; i < 100_000; i++) { // one new key every 100 ms, so 600 per window
            window.tryAcquire("ip-" + i, 5);
            now.addAndGet(100);
            most = Math.max(most, window.trackedKeys());
        }
        assertThat(most).as("at most two windows of keys").isLessThanOrEqualTo(1_200);
    }

    @Test
    void cleanupKeepsAKeyThatIsStillAtItsLimit() {
        window.tryAcquire("old", 2);
        now.addAndGet(50_000);
        window.tryAcquire("busy", 2);
        window.tryAcquire("busy", 2);
        now.addAndGet(10_000);

        // This call runs the cleanup.
        assertThat(window.tryAcquire("busy", 2)).as("milliseconds to wait").isEqualTo(50_000);
        assertThat(window.trackedKeys()).isEqualTo(1);
    }

    @Test
    void aClockThatMovesBackKeepsTheLimitAndOnlyDelaysTheCleanup() {
        window.tryAcquire("a", 1);
        now.addAndGet(-600_000);
        assertThat(window.tryAcquire("a", 1)).as("10 minutes longer").isEqualTo(660_000);
        window.tryAcquire("b", 1);

        now.addAndGet(659_999);
        window.tryAcquire("c", 1);
        assertThat(window.trackedKeys()).as("not cleaned yet").isEqualTo(3);
        now.addAndGet(1);
        window.tryAcquire("c", 1);
        assertThat(window.trackedKeys()).as("only c").isEqualTo(1);
    }

    /** The next cleanup time overflows here, so every call cleans up: slower, but the limit still holds. */
    @Test
    void theLimitHoldsAtTheEndOfTheClockRange() {
        now.set(Long.MAX_VALUE - 1_000);
        assertThat(window.tryAcquire("a", 1)).isZero();
        now.addAndGet(500);
        assertThat(window.tryAcquire("a", 1)).isEqualTo(59_500);
        assertThat(window.trackedKeys()).isEqualTo(1);
    }

    /** Every round starts with an expired key, so the cleanup removes it while the other threads use it. */
    @Test
    void callsAtTheMomentOfACleanupDoNotPassTheLimit() throws Exception {
        int threads = 8;
        CyclicBarrier start = new CyclicBarrier(threads);
        Callable<Boolean> call = () -> {
            start.await();
            return window.tryAcquire("same", 3) == 0;
        };
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int round = 0; round < 5_000; round++) {
                List<Boolean> allowed = new ArrayList<>();
                for (Future<Boolean> result : pool.invokeAll(Collections.nCopies(threads, call))) {
                    allowed.add(result.get());
                }
                assertThat(allowed).as("round " + round).filteredOn(ok -> ok).hasSize(3);
                now.addAndGet(60_000);
            }
        }
    }
}
