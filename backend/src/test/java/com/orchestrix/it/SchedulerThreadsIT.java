package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.TaskScheduler;

/** Found by scripts/crash-demo.mjs: with one scheduler thread, a busy worker recovered leases about 20 s late. */
class SchedulerThreadsIT extends IntegrationTestBase {

    @Autowired TaskScheduler scheduler;

    @Test
    void aBusyJobDoesNotHoldUpTheOtherJobs() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch otherJobsRan = new CountDownLatch(4);
        try {
            scheduler.schedule(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, Instant.now());
            for (int i = 0; i < 4; i++) {
                scheduler.schedule(otherJobsRan::countDown, Instant.now());
            }
            assertThat(otherJobsRan.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }
}
