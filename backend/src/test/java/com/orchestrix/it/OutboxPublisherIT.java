package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import com.orchestrix.events.OutboxPublisher;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.PlatformTransactionManager;

/** Publisher behaviour against a real database with a scripted broker (Kafka itself is off here). */
class OutboxPublisherIT extends IntegrationTestBase {

    @Autowired OrchestrixProperties properties;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired OrchestrixMetrics metrics;

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> broker = mock(KafkaTemplate.class);

    private long insertEvent(String type, long executionId) {
        return jdbc.queryForObject("""
                INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, payload)
                VALUES ('TASK', 1, ?, jsonb_build_object('executionId', ?::bigint)) RETURNING id""",
                Long.class, type, executionId);
    }

    private static ProducerRecord<String, String> anyRecord() {
        return any();
    }

    private static ProducerRecord<String, String> recordWith(String eventType) {
        return argThat(r -> r != null && r.value().contains(eventType));
    }

    private OutboxPublisher publisher() {
        return new OutboxPublisher(jdbc, broker, properties, transactionManager, metrics);
    }

    @Test
    void brokerFailureKeepsEventsAndStopsTheBatchToPreserveOrder() {
        long first = insertEvent("FIRST", 7);
        long second = insertEvent("SECOND", 7);
        when(broker.send(anyRecord())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("down")));

        assertThat(publisher().publishBatch()).isZero();

        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, first)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class)).isEqualTo(2);
        // The second event was never attempted, so it cannot overtake the first one.
        verify(broker, never()).send(recordWith("SECOND"));
        assertThat(second).isGreaterThan(first);
    }

    @Test
    void anEventKafkaCanNeverAcceptIsSetAsideAndDoesNotBlockTheRest() {
        long tooLarge = insertEvent("TOO_LARGE", 7);
        long next = insertEvent("NEXT", 8);
        when(broker.send(recordWith("TOO_LARGE")))
                .thenReturn(CompletableFuture.failedFuture(new RecordTooLargeException("too large")));
        when(broker.send(recordWith("NEXT")))
                .thenReturn(CompletableFuture.completedFuture(new SendResult<>(null, null)));

        assertThat(publisher().publishBatch()).isEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT failed_at IS NOT NULL AND last_error LIKE '%too large%' FROM outbox_events WHERE id = ?",
                Boolean.class, tooLarge)).isTrue();
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE id = ?", Boolean.class, next)).isTrue();
        assertThat(publisher().publishBatch()).isZero(); // the failed event is not tried again by itself
    }

    @Test
    void successfulSendMarksEventsPublishedWithKeyAndEventId() {
        long id = insertEvent("TASK_READY", 42);
        when(broker.send(anyRecord()))
                .thenReturn(CompletableFuture.completedFuture(new SendResult<>(null, null)));

        assertThat(publisher().publishBatch()).isEqualTo(1);
        assertThat(publisher().publishBatch()).isZero(); // nothing left, nothing re-sent

        verify(broker).send(argThat((ProducerRecord<String, String> r) -> r.topic().equals(properties.kafka().topic())
                && r.key().equals("42") && r.value().contains("\"eventId\": " + id)));
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE id = ?", Boolean.class, id)).isTrue();
    }

    @Test
    void aSecondPublisherWaitsItsTurnSoItCannotOvertake() {
        insertEvent("FIRST", 7);
        List<Integer> sentBySecondNode = new ArrayList<>();
        when(broker.send(anyRecord())).thenAnswer(call -> {
            // The first node is in the middle of its batch; its rows are locked but not published yet.
            insertEvent("LATER", 7);
            sentBySecondNode.add(CompletableFuture.supplyAsync(() -> publisher().publishBatch()).get(5, TimeUnit.SECONDS));
            return CompletableFuture.completedFuture(new SendResult<>(null, null));
        });

        assertThat(publisher().publishBatch()).isEqualTo(1);
        assertThat(sentBySecondNode).containsExactly(0);
    }
}
