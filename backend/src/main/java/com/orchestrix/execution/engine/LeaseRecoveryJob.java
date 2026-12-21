package com.orchestrix.execution.engine;

import com.orchestrix.common.observability.OrchestrixMetrics;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Finds RUNNING tasks whose lease expired (crashed or stuck worker) and hands each to the engine. */
@Component
public class LeaseRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(LeaseRecoveryJob.class);

    private final JdbcTemplate jdbc;
    private final ExecutionEngine engine;
    private final ConcurrencyRetry retry;
    private final OrchestrixMetrics metrics;

    public LeaseRecoveryJob(JdbcTemplate jdbc, ExecutionEngine engine, ConcurrencyRetry retry, OrchestrixMetrics metrics) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.retry = retry;
        this.metrics = metrics;
    }

    /** Returns how many expired leases were found. Each one is recovered in its own transaction. */
    public int recoverExpired() {
        List<Long> expired = jdbc.queryForList(
                "SELECT id FROM task_executions WHERE status = 'RUNNING' AND lease_expires_at < now() ORDER BY id LIMIT 100",
                Long.class);
        for (Long taskId : expired) {
            try {
                retry.run("lease-recovery", () -> {
                    engine.recoverExpiredLease(taskId);
                    return null;
                });
            } catch (RuntimeException e) {
                log.error("Lease recovery failed for task {}", taskId, e);
            }
        }
        metrics.leasesRecovered(expired.size());
        return expired.size();
    }
}
