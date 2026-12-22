package com.orchestrix.execution.engine;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs up to N tasks at the same time on this node. A task is claimed only when a slot is free,
 * so claimed work never waits in memory while its lease runs down.
 *
 * Each slot has its own lease owner ("worker-ab12cd34#2"). With one shared owner, a stuck slot and
 * a second slot running the same task later (after an operator retry resets the attempt count)
 * could hold the same (owner, attempt) pair, and the stuck slot's late result would be accepted.
 */
@Component
public class WorkerPool {

    private static final Logger log = LoggerFactory.getLogger(WorkerPool.class);

    private final TaskWorker worker;
    private final int concurrency;
    private final long shutdownGraceMs;
    private final BlockingQueue<String> freeSlots;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean stopping;

    public WorkerPool(TaskWorker worker, OrchestrixProperties properties, OrchestrixMetrics metrics) {
        this.worker = worker;
        this.concurrency = properties.worker().concurrency();
        this.shutdownGraceMs = properties.worker().shutdownGraceMs();
        this.freeSlots = new ArrayBlockingQueue<>(concurrency);
        for (int i = 1; i <= concurrency; i++) {
            freeSlots.add(worker.workerId() + "#" + i);
        }
        metrics.workerSlots(this::busySlots, concurrency);
    }

    /**
     * Claims tasks until no slot is free or nothing is claimable, and starts each one. Called by the
     * poll timer, and again whenever a task finishes, so newly unblocked tasks start at once.
     */
    public void fill() {
        String slot;
        while ((slot = freeSlots.poll()) != null) {
            Optional<ClaimedTask> claimed = Optional.empty();
            try {
                // Checked after taking the slot: shutdown() waits for every slot, so it cannot miss this claim.
                if (!stopping) {
                    claimed = worker.claimNext(slot);
                }
            } finally {
                if (claimed.isEmpty()) {
                    freeSlots.add(slot);
                }
            }
            if (claimed.isEmpty()) {
                return;
            }
            ClaimedTask task = claimed.get();
            executor.execute(() -> run(task));
        }
    }

    private void run(ClaimedTask task) {
        try {
            worker.runClaimed(task);
        } catch (RuntimeException e) {
            // The task stays RUNNING until its lease expires, then lease recovery reschedules it.
            log.error("Task {} attempt {} could not be completed", task.taskId(), task.attempt(), e);
        } finally {
            freeSlots.add(task.workerId());
        }
        try {
            fill();
        } catch (RuntimeException e) {
            log.error("Claiming after task {} failed; the next poll tries again", task.taskId(), e);
        }
    }

    public int concurrency() {
        return concurrency;
    }

    public int busySlots() {
        return concurrency - freeSlots.size();
    }

    /** Graceful shutdown: claim nothing new and let running tasks record their results. */
    @PreDestroy
    void shutdown() throws InterruptedException {
        stopping = true;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownGraceMs);
        for (int i = 0; i < concurrency; i++) {
            if (freeSlots.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS) == null) {
                log.warn("Shutdown grace period is over with tasks still running; their leases will expire");
                break;
            }
        }
        executor.shutdownNow();
    }
}
