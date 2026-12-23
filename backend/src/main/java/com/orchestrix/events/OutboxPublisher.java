package com.orchestrix.events;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Transactional outbox relay. State changes already wrote outbox_events rows in their own
 * transaction; this job sends unpublished rows to Kafka in id order and marks them published.
 *
 * Guarantees: at-least-once. If the app dies after Kafka acknowledged a message but before
 * published_at commits, the row is sent again on restart. Consumers deduplicate by eventId
 * (inbox_events). Only one app instance publishes at a time: two of them would work on
 * neighbouring batches and could send a later event of a run first. On a send failure the batch stops, so later events of the
 * same execution are not published ahead of an earlier one. The exception is an event Kafka can never
 * accept: it is marked failed and skipped, because waiting for it would block every other event.
 */
@Component
@ConditionalOnProperty(name = "orchestrix.kafka.enabled", havingValue = "true")
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH = 100;
    /** Any number that no other advisory lock in this database uses. */
    private static final long PUBLISHER_LOCK = 7_061_001L;
    /** Raise this when a field that consumers read changes its name or meaning. */
    static final int EVENT_SCHEMA_VERSION = 1;

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final TransactionTemplate transactions;
    private final OrchestrixMetrics metrics;

    public OutboxPublisher(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, OrchestrixProperties properties,
                           PlatformTransactionManager transactionManager, OrchestrixMetrics metrics) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.topic = properties.kafka().topic();
        this.transactions = new TransactionTemplate(transactionManager);
    }

    record Row(long id, String key, String message, String traceParent) {
    }

    @Scheduled(fixedDelayString = "${orchestrix.kafka.publish-interval-ms}")
    void scheduledPublish() {
        try {
            publishBatch();
        } catch (RuntimeException e) {
            log.warn("Outbox publish failed: {}", e.getMessage());
        }
    }

    /** Returns how many events were published. One transaction, so the row locks hold until commit. */
    public int publishBatch() {
        Integer sent = transactions.execute(status -> publishLocked());
        return sent == null ? 0 : sent;
    }

    private int publishLocked() {
        // Held until this transaction ends, also when the process dies.
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, PUBLISHER_LOCK))) {
            return 0;
        }
        List<Row> rows = jdbc.query("""
                SELECT id,
                       COALESCE(payload->>'executionId', aggregate_id::text) AS msg_key,
                       (payload || jsonb_build_object('eventId', id, 'schemaVersion', %d, 'eventType', event_type,
                                                      'aggregateType', aggregate_type))::text AS message,
                       trace_parent
                FROM outbox_events
                WHERE published_at IS NULL AND failed_at IS NULL
                ORDER BY id
                LIMIT ?
                FOR UPDATE""".formatted(EVENT_SCHEMA_VERSION),
                (rs, i) -> new Row(rs.getLong("id"), rs.getString("msg_key"), rs.getString("message"),
                        rs.getString("trace_parent")), BATCH);
        int sent = 0;
        for (Row row : rows) {
            try {
                kafka.send(toRecord(row)).get(5, TimeUnit.SECONDS); // wait for the broker ack
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                if (canNeverBeSent(e)) {
                    jdbc.update("UPDATE outbox_events SET attempts = attempts + 1, failed_at = now(), last_error = left(?, 300) WHERE id = ?",
                            String.valueOf(rootCause(e)), row.id());
                    metrics.outboxEventSetAside();
                    log.error("Kafka can never accept outbox event {}; set it aside. See docs/runbook.md", row.id(), e);
                    continue;
                }
                jdbc.update("UPDATE outbox_events SET attempts = attempts + 1 WHERE id = ?", row.id());
                metrics.outboxSendFailed();
                log.warn("Kafka send failed for outbox event {}; will retry", row.id());
                break;
            }
            jdbc.update("UPDATE outbox_events SET published_at = now(), attempts = attempts + 1 WHERE id = ?", row.id());
            sent++;
        }
        return sent;
    }

    private ProducerRecord<String, String> toRecord(Row row) {
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, row.key(), row.message());
        if (row.traceParent() != null) {
            record.headers().add("traceparent", row.traceParent().getBytes(StandardCharsets.US_ASCII));
        }
        return record;
    }

    /**
     * Only errors about this one message. Anything else (broker down, timeout, no permission) would
     * hit the next message too, so the event stays in line and is tried again.
     */
    private static boolean canNeverBeSent(Exception e) {
        Throwable cause = rootCause(e);
        return cause instanceof RecordTooLargeException || cause instanceof SerializationException
                || cause instanceof InvalidRecordException;
    }

    private static Throwable rootCause(Throwable e) {
        return e.getCause() == null ? e : rootCause(e.getCause());
    }
}
