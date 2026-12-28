package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.MembershipService;
import com.orchestrix.identity.WorkspaceContext;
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
        "RESEND_API_KEY=test-key-not-real",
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
    @Autowired MembershipService memberships;

    @Test
    void everySampleWorkflowIsPublishedAndPassesNormalValidation() {
        List<String> definitions = jdbc.queryForList(
                "SELECT definition_json::text FROM workflow_versions WHERE status = 'PUBLISHED'", String.class);

        assertThat(definitions).hasSize(3).allSatisfy(json ->
                assertThat(validator.validateForRole(parser.parse(json), WorkspaceRole.MEMBER)).isEmpty());
    }

    @Test
    void theDemoAccountsExistWithTheirRolesAndCanSignIn() throws Exception {
        assertThat(jdbc.queryForList("""
                SELECT u.email || ' ' || m.workspace_id || ' ' || m.role
                FROM users u JOIN workspace_members m ON m.user_id = u.id ORDER BY u.id""", String.class))
                .containsExactly("admin@demo.local 1 ADMIN", "member@demo.local 1 MEMBER", "outsider@demo.local 2 ADMIN");
        for (String email : List.of("admin@demo.local", "member@demo.local", "outsider@demo.local")) {
            mvc.perform(login(email, "orchestrix-demo")).andExpect(status().isOk());
        }
    }

    @Test
    void visitorsCannotRegisterOrChangeMembers() throws Exception {
        mvc.perform(get("/api/v1/auth/options")).andExpect(status().isOk()).andExpect(jsonPath("$.selfService").value(false))
                .andExpect(jsonPath("$.demoAccountsEnabled").value(true));
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).content("""
                {"email":"visitor@example.com","password":"a long enough password","displayName":"Visitor"}"""))
                .andExpect(status().isForbidden());
        assertThatThrownBy(() -> memberships.remove(new WorkspaceContext(1L, 1L, WorkspaceRole.ADMIN), 2L))
                .isInstanceOf(ApiException.class);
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
        return login("admin@demo.local", password);
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder login(String email, String password) {
        return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
    }
}
