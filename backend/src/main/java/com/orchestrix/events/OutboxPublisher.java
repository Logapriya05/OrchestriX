package com.orchestrix.events;

import com.orchestrix.common.config.OrchestrixProperties;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
 * (inbox_events). FOR UPDATE SKIP LOCKED lets several app instances run this job without
 * sending the same row concurrently. On a send failure the batch stops, so later events of the
 * same execution are not published ahead of an earlier one.
 */
@Component
@ConditionalOnProperty(name = "orchestrix.kafka.enabled", havingValue = "true")
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH = 100;

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final TransactionTemplate transactions;

    public OutboxPublisher(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, OrchestrixProperties properties,
                           PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.topic = properties.kafka().topic();
        this.transactions = new TransactionTemplate(transactionManager);
    }

    record Row(long id, String key, String message) {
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
        List<Row> rows = jdbc.query("""
                SELECT id,
                       COALESCE(payload->>'executionId', aggregate_id::text) AS msg_key,
                       (payload || jsonb_build_object('eventId', id, 'eventType', event_type,
                                                      'aggregateType', aggregate_type))::text AS message
                FROM outbox_events
                WHERE published_at IS NULL
                ORDER BY id
                LIMIT ?
                FOR UPDATE SKIP LOCKED""",
                (rs, i) -> new Row(rs.getLong("id"), rs.getString("msg_key"), rs.getString("message")), BATCH);
        int sent = 0;
        for (Row row : rows) {
            try {
                kafka.send(topic, row.key(), row.message()).get(5, TimeUnit.SECONDS); // wait for the broker ack
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                jdbc.update("UPDATE outbox_events SET attempts = attempts + 1 WHERE id = ?", row.id());
                log.warn("Kafka send failed for outbox event {}; will retry", row.id());
                break;
            }
            jdbc.update("UPDATE outbox_events SET published_at = now(), attempts = attempts + 1 WHERE id = ?", row.id());
            sent++;
        }
        return sent;
    }
}
