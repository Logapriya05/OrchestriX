package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.events.ConsumerLag;
import com.orchestrix.events.InboxService;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.WorkerScheduler;
import com.orchestrix.workflow.WorkflowService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The Kafka worker path end to end on a worker node whose timer jobs, including the PostgreSQL
 * poller, are replaced by a mock: the only way a task can run here is outbox -> Kafka -> consumer
 * -> inbox dedup -> atomic claim. ApiOnlyNodeIT covers a node that is not a worker.
 *
 * The context is closed after this class so its outbox publisher and consumer stop touching the
 * shared database while other test classes run.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "orchestrix.worker.enabled=true",
        "orchestrix.kafka.enabled=true",
        "spring.kafka.listener.auto-startup=true",
        "orchestrix.kafka.publish-interval-ms=100"
})
class KafkaEventPathIT extends IntegrationTestBase {

    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    static {
        if (org.testcontainers.DockerClientFactory.instance().isDockerAvailable()) {
            KAFKA.start();
        }
    }

    @MockitoBean WorkerScheduler timerJobs;
    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired InboxService inbox;
    @Autowired ConsumerLag consumerLag;
    @Autowired KafkaListenerEndpointRegistry listeners;
    @Autowired MeterRegistry meters;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ObjectMapper mapper;
    @Autowired OrchestrixProperties properties;

    private static final AtomicLong TEST_NUMBER = new AtomicLong();

    /**
     * The base class truncates tables with RESTART IDENTITY, but the Kafka topic keeps events from
     * earlier tests. Real event ids are never reused, so give each test its own id range; otherwise a
     * late event from a previous test could take the inbox slot of a new event with the same id.
     */
    @BeforeEach
    void uniqueEventIds() {
        jdbc.queryForObject("SELECT setval('outbox_events_id_seq', ?)", Long.class,
                TEST_NUMBER.incrementAndGet() * 1_000_000L);
    }

    private long startChain() throws Exception {
        long wf = workflows.create(ADMIN, "kafka chain " + System.nanoTime(), null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[
                  {"id":"one","type":"text.transform","params":{"operation":"UPPERCASE","text":"via kafka"}},
                  {"id":"two","type":"text.transform","params":{"operation":"REVERSE","inputFrom":"one"},"dependsOn":["one"]}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        return executions.start(ADMIN, wf, null).executionId();
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    @Test
    void workflowCompletesThroughKafkaWithThePollerOff() throws Exception {
        long ex = startChain();
        await("execution completes", () -> executions.get(ADMIN, ex).status().equals("COMPLETED"));

        ExecutionDto done = executions.get(ADMIN, ex);
        assertThat(done.tasks().get(1).output().path("result").asText()).isEqualTo("AKFAK AIV");
        await("outbox drained", () -> jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class) == 0);
        assertThat(inboxRowsForThisTest()).isEqualTo(2); // one per READY task
    }

    @Test
    void redeliveredEventsDoNotRunATaskAgain() throws Exception {
        long ex = startChain();
        await("execution completes", () -> executions.get(ADMIN, ex).status().equals("COMPLETED"));
        long startsBefore = countStarts(ex);

        // Re-send every READY event exactly as the publisher did (what a producer retry or rebalance would cause).
        List<String> readyEvents = jdbc.queryForList("""
                SELECT (payload || jsonb_build_object('eventId', id, 'eventType', event_type, 'aggregateType', aggregate_type))::text
                FROM outbox_events WHERE payload->'data'->>'status' = 'READY'""", String.class);
        assertThat(readyEvents).hasSize(2);
        for (String event : readyEvents) {
            kafka.send(properties.kafka().topic(), String.valueOf(ex), event).get();
            kafka.send(properties.kafka().topic(), String.valueOf(ex), event).get();
        }
        Thread.sleep(3000); // give the consumer time to (not) act

        assertThat(countStarts(ex)).isEqualTo(startsBefore);
        assertThat(executions.get(ADMIN, ex).tasks()).allMatch(t -> t.attemptCount() == 1);
        assertThat(inboxRowsForThisTest()).isEqualTo(2);
    }

    @Test
    void anEventTheConsumerCannotReadGoesToTheDeadLetterTopicAndTheNextOneStillRuns() throws Exception {
        String topic = properties.kafka().topic();
        kafka.send(topic, 0, "bad", "not json").get();
        kafka.send(topic, 0, "bad", "{\"eventId\":1,\"schemaVersion\":99,\"eventType\":\"X\",\"aggregateType\":\"TASK\"}").get();
        long ex = startChain();

        await("execution completes", () -> executions.get(ADMIN, ex).status().equals("COMPLETED"));
        await("both dead letters counted", () -> meters.counter("orchestrix.events.dead_lettered").count() == 2);
        try (var consumer = new KafkaConsumer<String, String>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringDeserializer(), new StringDeserializer())) {
            var partition = new TopicPartition(topic + ".dlt", 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            List<String> dead = new ArrayList<>();
            await("dead letters readable", () -> {
                consumer.poll(Duration.ofMillis(500)).forEach(r -> dead.add(r.value()));
                return dead.size() >= 2;
            });
            assertThat(dead.get(0)).isEqualTo("not json");
        }
        // The dashboard and the runbook rely on this one, which comes from the Kafka client itself.
        assertThat(meters.find("kafka.consumer.fetch.manager.records.lag.max").gauges()).isNotEmpty();
    }

    @Test
    void consumerLagGrowsWhileTheConsumerIsDownAndDropsToZeroWhenItCatchesUp() throws Exception {
        await("earlier events handled", () -> lag() == 0);
        listeners.stop();
        long first = startChain();
        await("events published", () -> lag() > 0);
        double before = lag();
        long second = startChain();
        await("more events published", () -> lag() > before);
        assertThat(executions.get(ADMIN, first).status()).isEqualTo("RUNNING");

        listeners.start();
        for (long run : List.of(first, second)) {
            await("execution completes", () -> executions.get(ADMIN, run).status().equals("COMPLETED"));
        }
        await("consumer caught up", () -> lag() == 0);
    }

    private double lag() {
        consumerLag.refresh();
        return meters.get("orchestrix.events.consumer_lag").gauge().value();
    }

    @Test
    void inboxAcceptsAnEventOncePerConsumer() {
        assertThat(inbox.firstDelivery("test-consumer", 42L, "TASK_READY")).isTrue();
        assertThat(inbox.firstDelivery("test-consumer", 42L, "TASK_READY")).isFalse();
        assertThat(inbox.firstDelivery("other-consumer", 42L, "TASK_READY")).isTrue();
    }

    private long inboxRowsForThisTest() {
        return jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id >= (SELECT min(id) FROM outbox_events)",
                Long.class);
    }

    private long countStarts(long executionId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE execution_id = ? AND action = 'TASK_STARTED'",
                Long.class, executionId);
    }
}
