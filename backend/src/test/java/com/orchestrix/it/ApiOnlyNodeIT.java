package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.events.ConsumerLag;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.workflow.WorkflowService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * A node with ORCHESTRIX_WORKER_ENABLED=false (set by the base class) and Kafka on. It still sends
 * events, so that worker nodes hear about new tasks, but must not run a task itself.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "orchestrix.kafka.enabled=true",
        "spring.kafka.listener.auto-startup=true",
        "orchestrix.kafka.publish-interval-ms=100"
})
class ApiOnlyNodeIT extends IntegrationTestBase {

    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.2");

    static {
        if (org.testcontainers.DockerClientFactory.instance().isDockerAvailable()) {
            KAFKA.start();
        }
    }

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskWorker worker;
    @Autowired ConsumerLag consumerLag;
    @Autowired KafkaListenerEndpointRegistry listeners;
    @Autowired MeterRegistry meters;
    @Autowired ObjectMapper mapper;

    @Test
    void publishesEventsButLeavesTheTaskForAWorkerNode() throws Exception {
        long wf = workflows.create(ADMIN, "api only", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[
                  {"id":"one","type":"text.transform","params":{"operation":"UPPERCASE","text":"hello"}}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        long ex = executions.start(ADMIN, wf, null).executionId();

        awaitAllEventsPublished();
        Thread.sleep(3000); // give a wrongly started consumer time to act

        ExecutionDto waiting = executions.get(ADMIN, ex);
        assertThat(waiting.status()).isEqualTo("RUNNING");
        assertThat(waiting.tasks()).allMatch(t -> t.status().equals("READY") && t.attemptCount() == 0);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox_events", Long.class)).isZero();
        // Not in the consumer group either: it would hold partitions that worker nodes should read.
        assertThat(listeners.getListenerContainers()).isEmpty();
        // The unread events stay visible as lag, so an installation without any worker can be noticed.
        consumerLag.refresh();
        assertThat(meters.get("orchestrix.events.consumer_lag").gauge().value()).isPositive();

        worker.runOnce(); // what a worker node's poller does
        assertThat(executions.get(ADMIN, ex).status()).isEqualTo("COMPLETED");
    }

    private void awaitAllEventsPublished() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class) > 0) {
            assertThat(System.nanoTime()).as("events published within 60 s").isLessThan(deadline);
            Thread.sleep(100);
        }
    }
}
