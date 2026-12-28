package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * PostgreSQL cannot store the NUL character (U+0000), but JSON can carry it as an escape. Wherever it
 * appears in a request body the answer is a 400 that names the field, before any work is done.
 */
@AutoConfigureMockMvc
class NulInputIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    private String token;

    @BeforeEach
    void signIn() throws Exception {
        String body = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@demo.local\",\"password\":\"orchestrix-demo\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        token = mapper.readTree(body).path("token").asText();
    }

    private MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder request, String body) {
        return request.header("Authorization", "Bearer " + token).header("X-Workspace-Id", 1)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /** NUL is written as <NUL> here and sent as the JSON escape. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            /auth/login             | email       | {"email":"a<NUL>@demo.local","password":"x"}
            /auth/register          | displayName | {"email":"new@demo.local","password":"long-enough-password","displayName":"A<NUL>"}
            /workspaces             | name        | {"name":"Team<NUL>"}
            /members                | email       | {"email":"a<NUL>@demo.local","role":"MEMBER"}
            /schedules              | timezone    | {"workflowId":1,"cron":"0 0 9 * * *","timezone":"UTC<NUL>"}
            /workflows              | name        | {"name":"a<NUL>b","definition":{"schemaVersion":1,"tasks":[]}}
            /workflows              | description | {"name":"a","description":"<NUL>","definition":{"schemaVersion":1,"tasks":[]}}
            /workflows/1/versions   | definition.tasks[0].params.text | {"definition":{"schemaVersion":1,"tasks":[{"id":"a","type":"text.transform","params":{"text":"x<NUL>"}}]}}
            /workflow-proposals     | goal        | {"goal":"add 2 and 3<NUL>"}
            /workflow-proposals/1/accept | name   | {"name":"a<NUL>"}
            /workflow-proposals/1/reject | comment | {"comment":"a<NUL>"}
            /approvals/1/approve    | comment     | {"comment":"a<NUL>"}
            /approvals/1/reject     | comment     | {"comment":"a<NUL>"}
            """)
    void nulInAnyTextFieldIsABadRequestThatNamesTheField(String path, String field, String body) throws Exception {
        mvc.perform(asAdmin(post("/api/v1" + path), body.replace("<NUL>", "\\u0000")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Invalid request"))
                .andExpect(jsonPath("$.errors[0]", startsWith(field + ": ")));
    }

    @Test
    void nulInAParameterNameIsABadRequest() throws Exception {
        mvc.perform(asAdmin(post("/api/v1/workflows"), """
                        {"name":"a","definition":{"schemaVersion":1,"tasks":[
                          {"id":"a","type":"text.transform","params":{"te\\u0000xt":"x"}}]}}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0]", startsWith("definition.tasks[0].params: ")));
    }

    @Test
    void aGoalWithNulNeverReachesTheModel() throws Exception {
        mvc.perform(asAdmin(post("/api/v1/workflow-proposals"), "{\"goal\":\"add 2 and 3\\u0000\"}"))
                .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_requests", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_proposals", Long.class)).isZero();
    }

    @Test
    void otherSpecialCharactersAreStillAcceptedUnchanged() throws Exception {
        // The last part is a backslash followed by "u0000": six ordinary characters, not a NUL.
        String text = "line one\nline two\ttab \u0001 தமிழ் 🚀 \\u0000";
        String body = mapper.writeValueAsString(java.util.Map.of("name", "special", "description", text,
                "definition", java.util.Map.of("schemaVersion", 1, "tasks", java.util.List.of(java.util.Map.of(
                        "id", "a", "type", "text.transform",
                        "params", java.util.Map.of("operation", "TRIM", "text", text))))));

        JsonNode created = mapper.readTree(mvc.perform(asAdmin(post("/api/v1/workflows"), body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(created.path("description").asText()).isEqualTo(text);
        mvc.perform(get("/api/v1/workflows/" + created.path("id").asLong() + "/versions/1")
                        .header("Authorization", "Bearer " + token).header("X-Workspace-Id", 1))
                .andExpect(jsonPath("$.definition.tasks[0].params.text").value(text));
    }

    @Test
    void aBodyWithoutTextAndAMissingOptionalBodyStillWork() throws Exception {
        mvc.perform(asAdmin(patch("/api/v1/members/2"), "{\"role\":\"MEMBER\"}")).andExpect(status().isNoContent());
        // No body at all: the request gets as far as looking for the proposal.
        mvc.perform(post("/api/v1/workflow-proposals/999/reject").header("Authorization", "Bearer " + token)
                .header("X-Workspace-Id", 1)).andExpect(status().isNotFound());
    }
}
