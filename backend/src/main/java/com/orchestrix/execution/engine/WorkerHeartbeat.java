package com.orchestrix.execution.engine;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Says "this worker is alive" in the database, so any node can count the workers. It is for people
 * and alerts only: leases, not this table, decide when a task is taken over.
 */
@Component
public class WorkerHeartbeat {

    /** Three missed beats. */
    public static final int ALIVE_SECONDS = 15;
    static final long INTERVAL_MS = 5000;

    private static final Logger log = LoggerFactory.getLogger(WorkerHeartbeat.class);

    private final JdbcTemplate jdbc;
    private final TaskWorker worker;
    private final WorkerPool pool;
    private volatile boolean registered;

    public WorkerHeartbeat(JdbcTemplate jdbc, TaskWorker worker, WorkerPool pool) {
        this.jdbc = jdbc;
        this.worker = worker;
        this.pool = pool;
    }

    public void beat() {
        jdbc.update("""
                INSERT INTO worker_nodes (worker_id, slots, last_seen_at) VALUES (?, ?, now())
                ON CONFLICT (worker_id) DO UPDATE SET last_seen_at = now()""", worker.workerId(), pool.concurrency());
        registered = true;
        // Each start gets a new id, so rows of crashed processes would add up.
        jdbc.update("DELETE FROM worker_nodes WHERE last_seen_at < now() - INTERVAL '1 hour'");
    }

    /** A normal shutdown is visible at once. */
    @PreDestroy
    void leave() {
        if (!registered) {
            return;
        }
        try {
            jdbc.update("DELETE FROM worker_nodes WHERE worker_id = ?", worker.workerId());
        } catch (RuntimeException e) {
            log.debug("Could not sign off; the row expires by itself", e);
        }
    }
}
