package com.orchestrix.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RetryPolicyTest {

    @Test
    void delayGrowsExponentiallyWithinJitterBounds() {
        RetryPolicy low = new RetryPolicy(1000, 30_000, () -> 0.0);
        RetryPolicy high = new RetryPolicy(1000, 30_000, () -> 0.999999);
        // attempt 1 -> window [500, 1000), attempt 2 -> [1000, 2000), attempt 3 -> [2000, 4000)
        assertThat(low.delayAfter(1).toMillis()).isEqualTo(500);
        assertThat(high.delayAfter(1).toMillis()).isBetween(999L, 1000L);
        assertThat(low.delayAfter(2).toMillis()).isEqualTo(1000);
        assertThat(low.delayAfter(3).toMillis()).isEqualTo(2000);
    }

    @Test
    void delayIsCappedAndNeverOverflows() {
        RetryPolicy policy = new RetryPolicy(1000, 30_000, () -> 0.999999);
        assertThat(policy.delayAfter(10).toMillis()).isLessThanOrEqualTo(30_000);
        assertThat(policy.delayAfter(1_000).toMillis()).isBetween(15_000L, 30_000L);
    }
}
