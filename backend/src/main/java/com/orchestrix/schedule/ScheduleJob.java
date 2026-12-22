package com.orchestrix.schedule;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.observability.OrchestrixMetrics;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

/** Finds due cron schedules and fires each in its own transaction. Safe to run on several nodes at once. */
@Component
public class ScheduleJob {

    private static final Logger log = LoggerFactory.getLogger(ScheduleJob.class);

    private final WorkflowScheduleRepository schedules;
    private final ScheduleFirer firer;
    private final OrchestrixMetrics metrics;
    private final Clock clock;

    public ScheduleJob(WorkflowScheduleRepository schedules, ScheduleFirer firer, OrchestrixMetrics metrics, Clock clock) {
        this.schedules = schedules;
        this.firer = firer;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Returns how many runs this call started. */
    public int fireDue() {
        int started = 0;
        for (Long id : schedules.findDueIds(clock.instant(), PageRequest.of(0, 100))) {
            try {
                if (fireOne(id)) {
                    started++;
                }
            } catch (RuntimeException e) {
                // Unexpected (e.g. database down): nothing was committed, so the next poll tries again.
                log.error("Firing schedule {} failed", id, e);
            }
        }
        return started;
    }

    private boolean fireOne(Long id) {
        try {
            boolean fired = firer.fire(id);
            if (fired) {
                metrics.scheduleFired(true);
                metrics.executionStarted(true);
            }
            return fired;
        } catch (ApiException e) {
            // The run cannot start (no published version, creator lost access, ...). That transaction
            // rolled back, so the reason is stored in a new one.
            if (firer.recordFailure(id, e.getMessage())) {
                metrics.scheduleFired(false);
                log.warn("Schedule {} could not start its workflow: {}", id, e.getMessage());
            }
            return false;
        }
    }
}
