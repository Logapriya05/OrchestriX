package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.execution.engine.WorkerHeartbeat;
import com.orchestrix.execution.engine.WorkerPool;
import com.orchestrix.workflow.WorkflowService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Metrics are exported in Prometheus format, and the AI circuit breaker opens after repeated
 * provider failures so later calls fail fast without reaching the provider.
 */
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@TestPropertySource(properties = {
        "orchestrix.ai.circuit.minimum-calls=2",
        "orchestrix.ai.circuit.open-seconds=600"
})
class ObservabilityIT extends IntegrationTestBase {

    private static final String WORKERS_ALIVE = "orchestrix_workers_alive{application=\"orchestrix\"} ";

    @Autowired MockMvc mvc;
    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskWorker worker;
    @Autowired WorkerPool pool;
    @Autowired WorkerHeartbeat heartbeat;
    @Autowired ProposalService proposals;
    @Autowired ObjectMapper mapper;
    @Autowired MeterRegistry registry;

    @Test
    void prometheusEndpointExposesTaskExecutionAndQueueMetrics() throws Exception {
        long wf = workflows.create(ADMIN, "metrics", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[{"id":"a","type":"text.transform","params":{"operation":"UPPERCASE","text":"hi"}}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        executions.start(ADMIN, wf, null);
        worker.drain(5);

        String body = mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // Alert rules (observability/alerts.yml) depend on these names, and on counters that exist before the first event.
        assertThat(body).contains("orchestrix_execution_start_delay_seconds_bucket{application=\"orchestrix\",le=\"5.0\"} ")
                .contains("orchestrix_execution_start_delay_seconds_count{application=\"orchestrix\"} 1")
                .contains("orchestrix_lease_recovered_total{application=\"orchestrix\"} 0")
                .contains("orchestrix_outbox_set_aside_total{application=\"orchestrix\"} 0")
                .contains("orchestrix_events_dead_lettered_total{application=\"orchestrix\"} 0")
                .contains("orchestrix_schedules_fired_total{application=\"orchestrix\",outcome=\"failed\"} 0")
                .contains("hikaricp_connections_pending{");
        assertThat(body).contains("orchestrix_task_duration_seconds_count{")
                .contains("tool=\"text.transform\"").contains("outcome=\"SUCCESS\"")
                .contains("orchestrix_executions_started_total")
                .contains("orchestrix_tasks_ready ")
                .contains("orchestrix_outbox_backlog ")
                .contains("resilience4j_circuitbreaker_state");
    }

    @Test
    void livingWorkersAreCountedAndSilentOnesAreNot() throws Exception {
        jdbc.update("INSERT INTO worker_nodes VALUES ('crashed', 8, now() - INTERVAL '1 minute')");
        jdbc.update("INSERT INTO worker_nodes VALUES ('long-gone', 8, now() - INTERVAL '2 hours')");
        assertThat(metrics()).contains(WORKERS_ALIVE + "0.0");

        heartbeat.beat();
        heartbeat.beat(); // the same worker again

        assertThat(metrics()).contains(WORKERS_ALIVE + "1.0")
                .contains("orchestrix_workers_capacity{application=\"orchestrix\"} " + (double) pool.concurrency());
        assertThat(jdbc.queryForList("SELECT worker_id FROM worker_nodes", String.class))
                .contains("crashed").doesNotContain("long-gone");
    }

    /** The alert ApiErrors needs a counter that is 0 before the first error, not one that appears with it. */
    @Test
    void serverErrorsAreCountedFromZeroOverAllStatusesAndAddresses() throws Exception {
        assertThat(metrics()).contains("orchestrix_http_server_errors_total{application=\"orchestrix\"} 0.0");

        answered("503", "SERVER_ERROR", "/api/v1/workflows", 3);
        answered("500", "SERVER_ERROR", "/api/v1/me", 1);
        answered("404", "CLIENT_ERROR", "/api/v1/me", 7);
        answered("200", "SUCCESS", "/api/v1/me", 7);

        assertThat(metrics()).contains("orchestrix_http_server_errors_total{application=\"orchestrix\"} 4.0");
    }

    private void answered(String status, String outcome, String uri, int times) {
        Timer timer = registry.timer("http.server.requests", "error", "none", "exception", "none", "method", "GET",
                "outcome", outcome, "status", status, "uri", uri);
        for (int i = 0; i < times; i++) {
            timer.record(Duration.ofMillis(1));
        }
    }

    private String metrics() throws Exception {
        return mvc.perform(get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
    }

    @Test
    void circuitOpensAfterRepeatedProviderTimeoutsAndThenFailsFast() {
        // The fake provider simulates a timeout when the goal says "timeout".
        assertThat(proposals.create(ADMIN, "timeout please").errorCategory()).isEqualTo("TIMEOUT");
        assertThat(proposals.create(ADMIN, "timeout again").errorCategory()).isEqualTo("TIMEOUT");

        ProposalDto blocked = proposals.create(ADMIN, "add 2 and 3");

        assertThat(blocked.errorCategory()).isEqualTo("CIRCUIT_OPEN");
        assertThat(blocked.status()).isEqualTo("FAILED");
    }
}
