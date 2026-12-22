package com.orchestrix.execution.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives the in-process worker, lease recovery and the deadline job on a timer. Disabled with
 * ORCHESTRIX_WORKER_ENABLED=false (tests drive TaskWorker and the jobs directly).
 */
@Component
@ConditionalOnProperty(name = "orchestrix.worker.enabled", havingValue = "true")
public class WorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerScheduler.class);

    private final TaskWorker worker;
    private final LeaseRecoveryJob recovery;
    private final DeadlineJob deadlines;

    public WorkerScheduler(TaskWorker worker, LeaseRecoveryJob recovery, DeadlineJob deadlines) {
        this.worker = worker;
        this.recovery = recovery;
        this.deadlines = deadlines;
    }

    @Scheduled(fixedDelayString = "${orchestrix.worker.poll-interval-ms}")
    void poll() {
        try {
            worker.drain(20);
        } catch (RuntimeException e) {
            log.error("Worker poll failed", e);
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
}
