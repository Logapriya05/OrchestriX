package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.workflow.WorkflowService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** Sends spans to a real Jaeger and reads them back: one request and the tasks it caused are one trace. */
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
class TracingIT extends IntegrationTestBase {

    static final GenericContainer<?> JAEGER = new GenericContainer<>("jaegertracing/all-in-one:1.76.0")
            .withExposedPorts(4318, 16686).waitingFor(Wait.forHttp("/").forPort(16686));

    @DynamicPropertySource
    static void collector(DynamicPropertyRegistry registry) {
        if (!JAEGER.isRunning()) {
            JAEGER.start();
        }
        registry.add("management.opentelemetry.tracing.export.otlp.endpoint",
                () -> "http://" + JAEGER.getHost() + ":" + JAEGER.getMappedPort(4318) + "/v1/traces");
        registry.add("management.tracing.sampling.probability", () -> 1.0);
    }

    @Autowired MockMvc mvc;
    @Autowired WorkflowService workflows;
    @Autowired TaskWorker worker;
    @Autowired ObjectMapper mapper;

    @Test
    void aRequestAndTheTasksItCausedAreOneTraceInTheCollector() throws Exception {
        long workflow = workflows.create(ADMIN, "traced", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[
                  {"id":"one","type":"text.transform","params":{"operation":"UPPERCASE","text":"x"}},
                  {"id":"two","type":"math.arithmetic","params":{"operation":"DIVIDE","operands":[1,0]},"maxAttempts":1,"dependsOn":["one"]}]}""")).id();
        workflows.publish(ADMIN, workflow, null);
        String token = mapper.readTree(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@demo.local\",\"password\":\"orchestrix-demo\"}"))
                .andReturn().getResponse().getContentAsString()).path("token").asText();
        mvc.perform(post("/api/v1/workflows/" + workflow + "/executions").header("Authorization", "Bearer " + token)
                .header("X-Workspace-Id", 1)).andExpect(status().is2xxSuccessful());
        worker.drain(5);

        String traceParent = jdbc.queryForObject("SELECT trace_parent FROM workflow_executions", String.class);
        String traceId = traceParent.split("-")[1];
        // The event that asks for the second task was written by a worker, not by the request.
        assertThat(jdbc.queryForList("SELECT split_part(trace_parent, '-', 2) FROM outbox_events WHERE event_type = 'TASK_READY'",
                String.class)).containsExactly(traceId, traceId);

        Map<String, JsonNode> spans = spansOf(traceId, 3);
        JsonNode request = spans.get("http post /api/v1/workflows/{workflowId}/executions");
        assertThat(request).as("spans: %s", spans.keySet()).isNotNull();
        for (String task : new String[] {"task text.transform", "task math.arithmetic"}) {
            assertThat(spans.get(task).path("references").get(0).path("spanID").asText())
                    .as("parent of " + task).isEqualTo(traceParent.split("-")[2]);
        }
        assertThat(spans.get("task text.transform").path("tags").toString()).contains("SUCCESS");
        assertThat(spans.get("task math.arithmetic").path("tags").toString()).contains("orchestrix.outcome").doesNotContain("SUCCESS");
    }

    private Map<String, JsonNode> spansOf(String traceId, int expected) throws Exception {
        URI uri = URI.create("http://" + JAEGER.getHost() + ":" + JAEGER.getMappedPort(16686) + "/api/traces/" + traceId);
        Map<String, JsonNode> byName = new HashMap<>();
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (int i = 0; i < 60 && byName.size() < expected; i++) { // spans are sent in batches
                Thread.sleep(500);
                String body = http.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()).body();
                mapper.readTree(body).path("data").path(0).path("spans").forEach(s -> byName.put(s.path("operationName").asText(), s));
            }
        }
        return byName;
    }
}
