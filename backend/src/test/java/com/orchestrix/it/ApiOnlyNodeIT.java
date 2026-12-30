package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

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
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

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
        // The publisher runs before the test's cleanup, so Kafka can already hold events that earlier tests left behind.
        consumerLag.refresh();
        double lagBefore = lag();

        long wf = workflows.create(ADMIN, "api only", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[
                  {"id":"one","type":"text.transform","params":{"operation":"UPPERCASE","text":"hello"}}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        long ex = executions.start(ADMIN, wf, null).executionId();

        // Checked first: with no listener in this node, nothing can run the task later, so no waiting is needed.
        // A listener would also join the consumer group and hold partitions that worker nodes should read.
        assertThat(listeners.getListenerContainers()).isEmpty();
        await().atMost(Duration.ofSeconds(60)).until(() -> countEvents("WHERE published_at IS NULL") == 0);
        // Kafka has every new event and none was read. The lag also makes an installation without any worker visible.
        consumerLag.refresh();
        assertThat(lag() - lagBefore).isEqualTo(countEvents(""));

        ExecutionDto waiting = executions.get(ADMIN, ex);
        assertThat(waiting.status()).isEqualTo("RUNNING");
        assertThat(waiting.tasks()).allMatch(t -> t.status().equals("READY") && t.attemptCount() == 0);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox_events", Long.class)).isZero();

        worker.runOnce(); // what a worker node's poller does
        assertThat(executions.get(ADMIN, ex).status()).isEqualTo("COMPLETED");
    }

    private double lag() {
        return meters.get("orchestrix.events.consumer_lag").gauge().value();
    }

    private long countEvents(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events " + where, Long.class);
    }
}
