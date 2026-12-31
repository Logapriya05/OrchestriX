package com.orchestrix.execution;

import com.orchestrix.common.config.OrchestrixProperties;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes finished runs and old events in small batches, each in its own transaction. Several nodes
 * may run it at once: SKIP LOCKED gives each a different batch. See docs/data-retention.md.
 */
@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);
    private static final int RUNS_PER_BATCH = 100;
    private static final int EVENTS_PER_BATCH = 5000;
    private static final int MAX_BATCHES = 200;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final OrchestrixProperties.Retention retention;
    private final boolean kafkaEnabled;

    public RetentionJob(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock,
                        OrchestrixProperties properties) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.retention = properties.retention();
        this.kafkaEnabled = properties.kafka().enabled();
    }

    public record Result(int runs, int outboxEvents, int inboxEvents) {
    }

    public Result purge() {
        Result result = new Result(repeat(this::deleteRuns, RUNS_PER_BATCH),
                repeat(this::deleteOutboxEvents, EVENTS_PER_BATCH), repeat(this::deleteInboxEvents, EVENTS_PER_BATCH));
        repeat(this::deleteExpiredSessions, EVENTS_PER_BATCH);
        if (result.runs() + result.outboxEvents() + result.inboxEvents() > 0) {
            log.info("Retention deleted {} run(s), {} outbox event(s), {} inbox event(s)",
                    result.runs(), result.outboxEvents(), result.inboxEvents());
        }
        return result;
    }

    private int repeat(java.util.function.IntSupplier batch, int batchSize) {
        int total = 0;
        for (int i = 0; i < MAX_BATCHES; i++) {
            Integer deleted = transactions.execute(status -> batch.getAsInt());
            total += deleted == null ? 0 : deleted;
            if (deleted == null || deleted < batchSize) {
                break;
            }
        }
        return total;
    }

    /** A cancelled or timed-out run can still have a tool running, so runs with a RUNNING task wait. */
    private int deleteRuns() {
        List<Long> runs = jdbc.queryForList("""
                SELECT e.id FROM workflow_executions e
                WHERE e.completed_at < ? AND e.status IN ('COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                  AND NOT EXISTS (SELECT 1 FROM task_executions t WHERE t.execution_id = e.id AND t.status = 'RUNNING')
                ORDER BY e.id LIMIT ? FOR UPDATE OF e SKIP LOCKED""", Long.class, before(retention.runs()), RUNS_PER_BATCH);
        if (runs.isEmpty()) {
            return 0;
        }
        Long[] ids = runs.toArray(Long[]::new);
        jdbc.update("DELETE FROM audit_events WHERE execution_id = ANY (?)", (Object) ids);
        jdbc.update("DELETE FROM approval_requests WHERE execution_id = ANY (?)", (Object) ids);
        jdbc.update("""
                DELETE FROM email_deliveries WHERE task_execution_id IN
                    (SELECT id FROM task_executions WHERE execution_id = ANY (?))""", (Object) ids);
        jdbc.update("""
                DELETE FROM task_dependencies WHERE task_execution_id IN
                    (SELECT id FROM task_executions WHERE execution_id = ANY (?))""", (Object) ids);
        jdbc.update("DELETE FROM task_executions WHERE execution_id = ANY (?)", (Object) ids);
        jdbc.update("DELETE FROM workflow_executions WHERE id = ANY (?)", (Object) ids);
        return ids.length;
    }

    /** With Kafka on, an event that was never delivered is kept, however old it is. */
    private int deleteOutboxEvents() {
        return jdbc.update("""
                DELETE FROM outbox_events WHERE id IN (
                    SELECT id FROM outbox_events WHERE created_at < ? AND (published_at IS NOT NULL OR NOT ?)
                    ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED)""", before(retention.events()), kafkaEnabled, EVENTS_PER_BATCH);
    }

    private int deleteInboxEvents() {
        return jdbc.update("""
                DELETE FROM inbox_events WHERE (consumer_name, event_id) IN (
                    SELECT consumer_name, event_id FROM inbox_events WHERE processed_at < ?
                    LIMIT ? FOR UPDATE SKIP LOCKED)""", before(retention.events()), EVENTS_PER_BATCH);
    }

    /** They are refused already; this only keeps the table small. */
    private int deleteExpiredSessions() {
        return jdbc.update("""
                DELETE FROM user_sessions WHERE id IN (
                    SELECT id FROM user_sessions WHERE expires_at < ? LIMIT ? FOR UPDATE SKIP LOCKED)""",
                before(Duration.ZERO), EVENTS_PER_BATCH);
    }

    private Timestamp before(Duration age) {
        return Timestamp.from(clock.instant().minus(age));
    }
}
