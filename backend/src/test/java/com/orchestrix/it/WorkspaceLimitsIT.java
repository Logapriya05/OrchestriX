package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.common.api.ApiException;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Per-workspace limits on changes, runs and AI spend, and the health checks a host uses. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "orchestrix.limits.workflow-changes-per-minute=1",
        "orchestrix.limits.runs-per-minute=1",
        "orchestrix.ai.daily-budget-usd=1.00"
})
class WorkspaceLimitsIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ProposalService proposals;

    private ResultActions send(String path, String email, long workspace, String body) throws Exception {
        String token = mapper.readTree(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}")).andReturn().getResponse()
                .getContentAsString()).path("token").asText();
        return mvc.perform(post(path).header("Authorization", "Bearer " + token).header("X-Workspace-Id", workspace)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String workflow(String name) {
        return """
                {"name":"%s","definition":{"schemaVersion":1,"tasks":[
                  {"id":"a","type":"text.transform","params":{"operation":"TRIM","text":"x"}}]}}""".formatted(name);
    }

    @Test
    void changesAndRunsAreLimitedPerWorkspace() throws Exception {
        send("/api/v1/workflows", "admin@demo.local", 1, workflow("one")).andExpect(status().isCreated());
        send("/api/v1/workflows", "admin@demo.local", 1, workflow("two")).andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));
        send("/api/v1/workflows", "outsider@demo.local", 2, workflow("two")).andExpect(status().isCreated());

        send("/api/v1/workflows/1/publish", "admin@demo.local", 1, "").andExpect(status().isOk());
        send("/api/v1/workflows/1/executions", "admin@demo.local", 1, "").andExpect(status().isCreated());
        send("/api/v1/workflows/1/executions", "admin@demo.local", 1, "").andExpect(status().isTooManyRequests());
        // Publishing used up the separate limit for checks, publications and schedule changes.
        send("/api/v1/workflows/1/validate", "admin@demo.local", 1, "").andExpect(status().isTooManyRequests());
        send("/api/v1/schedules", "admin@demo.local", 1, "{\"workflowId\":1,\"cron\":\"0 9 * * *\",\"timezone\":\"UTC\"}")
                .andExpect(status().isTooManyRequests());
        send("/api/v1/workflows/2/validate", "outsider@demo.local", 2, "").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_executions", Long.class)).isEqualTo(1);
    }

    @Test
    void aiCallsStopWhenTheWorkspaceHasSpentItsDailyBudget() {
        proposals.create(ADMIN, "add 2 and 3");
        jdbc.update("UPDATE ai_requests SET estimated_cost = 1.00");

        Assertions.assertThatThrownBy(() -> proposals.create(ADMIN, "add 4 and 5"))
                .isInstanceOf(ApiException.class).hasMessageContaining("AI budget");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_requests", Long.class)).isEqualTo(1);
        proposals.create(OUTSIDER, "add 4 and 5"); // another workspace has its own budget

        jdbc.update("UPDATE ai_requests SET created_at = now() - interval '25 hours' WHERE workspace_id = 1");
        proposals.create(ADMIN, "add 4 and 5"); // yesterday's spend does not count
    }

    @Test
    void healthChecksForTheHostArePublic() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }
}
