package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ToolRegistry;
import com.orchestrix.workflow.spec.WorkflowSpecParser;
import com.orchestrix.workflow.spec.WorkflowValidator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The public demo's profile. Uses its own database, because it loads sample data the other tests do not expect. */
@SpringBootTest(properties = {
        "orchestrix.worker.enabled=false",
        "ORCHESTRIX_JWT_SECRET=test-only-secret-test-only-secret-1234",
        // The worst case: someone switches real email on for the demo host.
        "orchestrix.email.enabled=true",
        "orchestrix.email.api-key=test-key-not-real",
        "orchestrix.email.allowed-recipients=owner@example.com"
})
@ActiveProfiles("demo")
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class DemoProfileIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired WorkflowSpecParser parser;
    @Autowired WorkflowValidator validator;
    @Autowired ToolRegistry tools;

    @Test
    void everySampleWorkflowIsPublishedAndPassesNormalValidation() {
        List<String> definitions = jdbc.queryForList(
                "SELECT definition_json::text FROM workflow_versions WHERE status = 'PUBLISHED'", String.class);

        assertThat(definitions).hasSize(3).allSatisfy(json ->
                assertThat(validator.validateForRole(parser.parse(json), WorkspaceRole.MEMBER)).isEmpty());
    }

    @Test
    void failedSignInsDoNotLockADemoAccountForOtherVisitors() throws Exception {
        for (int i = 0; i < 6; i++) {
            mvc.perform(login("wrong")).andExpect(status().isUnauthorized());
        }
        mvc.perform(login("orchestrix-demo")).andExpect(status().isOk());
    }

    @Test
    void visitorsCannotSendEmailEvenIfItIsSwitchedOnByMistake() {
        assertThat(tools.contains("email.send")).isFalse();
        assertThat(validator.validateForRole(parser.parse("""
                {"schemaVersion": 1, "tasks": [{"id": "send", "type": "email.send",
                  "params": {"to": "owner@example.com", "subject": "Hi", "message": "x"}}]}"""), WorkspaceRole.ADMIN))
                .extracting(e -> e.code()).containsExactly("UNKNOWN_TASK_TYPE");
    }

    @Test
    void metricsAreNotPublicAndTheApiStillNeedsAToken() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/workflows")).andExpect(status().isUnauthorized());
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder login(String password) {
        return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"admin@demo.local\",\"password\":\"" + password + "\"}");
    }
}
