package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.workflow.WorkflowService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Metrics are exported in Prometheus format, and the AI circuit breaker opens after repeated
 * provider failures so later calls fail fast without reaching the provider.
 */
@AutoConfigureMockMvc
@AutoConfigureObservability
@TestPropertySource(properties = {
        "orchestrix.ai.circuit.minimum-calls=2",
        "orchestrix.ai.circuit.open-seconds=600"
})
class ObservabilityIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;
    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskWorker worker;
    @Autowired ProposalService proposals;
    @Autowired ObjectMapper mapper;

    @Test
    void prometheusEndpointExposesTaskExecutionAndQueueMetrics() throws Exception {
        long wf = workflows.create(ADMIN, "metrics", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[{"id":"a","type":"text.transform","params":{"operation":"UPPERCASE","text":"hi"}}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        executions.start(ADMIN, wf, null);
        worker.drain(5);

        String body = mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body).contains("orchestrix_task_duration_seconds_count{")
                .contains("tool=\"text.transform\"").contains("outcome=\"SUCCESS\"")
                .contains("orchestrix_executions_started_total")
                .contains("orchestrix_tasks_ready ")
                .contains("orchestrix_outbox_backlog ")
                .contains("resilience4j_circuitbreaker_state");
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
