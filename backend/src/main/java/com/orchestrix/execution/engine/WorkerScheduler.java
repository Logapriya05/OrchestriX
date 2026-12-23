package com.orchestrix.execution.engine;

import com.orchestrix.execution.RetentionJob;
import com.orchestrix.schedule.ScheduleJob;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives the in-process worker, lease recovery, the deadline job and cron schedules on a timer. Disabled with
 * ORCHESTRIX_WORKER_ENABLED=false (tests drive TaskWorker, WorkerPool and the jobs directly).
 */
@Component
@ConditionalOnProperty(name = "orchestrix.worker.enabled", havingValue = "true")
public class WorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerScheduler.class);

    private final WorkerPool pool;
    private final LeaseRecoveryJob recovery;
    private final DeadlineJob deadlines;
    private final ScheduleJob schedules;
    private final RetentionJob retention;
    private final WorkerHeartbeat heartbeat;

    public WorkerScheduler(WorkerPool pool, LeaseRecoveryJob recovery, DeadlineJob deadlines, ScheduleJob schedules,
                           RetentionJob retention, WorkerHeartbeat heartbeat) {
        this.heartbeat = heartbeat;
        this.retention = retention;
        this.pool = pool;
        this.recovery = recovery;
        this.deadlines = deadlines;
        this.schedules = schedules;
    }

    @Scheduled(fixedDelayString = "${orchestrix.worker.poll-interval-ms}")
    void poll() {
        try {
            pool.fill();
        } catch (RuntimeException e) {
            log.error("Worker poll failed", e);
        }
    }

    @Scheduled(fixedDelay = WorkerHeartbeat.INTERVAL_MS)
    void beat() {
        try {
            heartbeat.beat();
        } catch (RuntimeException e) {
            log.error("Worker heartbeat failed", e);
        }
    }

    /** A few minutes after startup, then every hour. */
    @Scheduled(initialDelay = 5, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
    void purgeOldData() {
        try {
            retention.purge();
        } catch (RuntimeException e) {
            log.error("Retention failed", e);
        }
    }

    @Scheduled(fixedDelayString = "${orchestrix.worker.recovery-interval-ms}")
    void recoverLeases() {
        try {
            int found = recovery.recoverExpired();
            if (found > 0) {
                log.info("Recovered {} expired task lease(s)", found);
            }
        } catch (RuntimeException e) {
            log.error("Lease recovery failed", e);
        }
    }

    @Scheduled(fixedDelayString = "${orchestrix.worker.recovery-interval-ms}")
    void enforceDeadlines() {
        try {
            DeadlineJob.Result result = deadlines.enforce();
            if (result.approvalsExpired() > 0 || result.executionsTimedOut() > 0) {
                log.info("Expired {} approval(s), timed out {} run(s)", result.approvalsExpired(), result.executionsTimedOut());
            }
        } catch (RuntimeException e) {
            log.error("Deadline check failed", e);
        }
    }

    @Scheduled(fixedDelayString = "${orchestrix.schedules.poll-interval-ms}")
    void fireSchedules() {
        try {
            int started = schedules.fireDue();
            if (started > 0) {
                log.info("Started {} scheduled run(s)", started);
            }
        } catch (RuntimeException e) {
            log.error("Schedule check failed", e);
        }
    }
}
