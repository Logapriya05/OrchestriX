package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.workflow.WorkflowService;
import jakarta.persistence.EntityManagerFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** The workflow list: a fixed number of queries, the response format from before paging, and the pages. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class WorkflowListIT extends IntegrationTestBase {

    private static final String UPDATED = "2026-01-01T00:00:00Z";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired WorkflowService workflows;
    @Autowired EntityManagerFactory entityManagerFactory;

    private String admin;

    @BeforeEach
    void signIn() throws Exception {
        admin = login("admin@demo.local");
    }

    // --- query count ---------------------------------------------------------------------------

    @Test
    void queryCountDoesNotGrowWithTheNumberOfWorkflows() {
        insertWorkflows(1, 30);
        long pagedAt30 = statementsFor(PageRequest.of(0, 20));
        long allAt30 = statementsFor(Pageable.unpaged());

        insertWorkflows(31, 300);
        assertThat(statementsFor(PageRequest.of(0, 20))).isEqualTo(pagedAt30).isEqualTo(2); // the page and the total
        assertThat(statementsFor(Pageable.unpaged())).isEqualTo(allAt30).isEqualTo(1);
    }

    @Test
    void queryCountDoesNotGrowWithThePageSize() {
        insertWorkflows(1, 150);
        assertThat(statementsFor(PageRequest.of(0, 5))).isEqualTo(2);
        assertThat(statementsFor(PageRequest.of(0, 100))).isEqualTo(2);
    }

    /** SQL statements Hibernate sends for one list call that returns full rows. */
    private long statementsFor(Pageable page) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        assertThat(workflows.list(ADMIN, page).getContent()).isNotEmpty()
                .allSatisfy(w -> assertThat(w.latestVersion()).isEqualTo(3));
        return statistics.getPrepareStatementCount();
    }

    // --- response format from before paging ----------------------------------------------------

    @Test
    void withoutParametersEveryWorkflowIsReturnedInTheOldFormat() throws Exception {
        insertWorkflows(1, 120); // more than the largest page
        list("", admin, 1).andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "120"))
                .andExpect(jsonPath("$", hasSize(120)))
                .andExpect(jsonPath("$[0].*", hasSize(8)))
                .andExpect(jsonPath("$[0].name").value("wf 120"))
                .andExpect(jsonPath("$[0].description").value("about 120"))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$[0].latestVersion").value(3))
                .andExpect(jsonPath("$[0].publishedVersion").value(2))
                .andExpect(jsonPath("$[0].createdAt").value(UPDATED))
                .andExpect(jsonPath("$[0].updatedAt").value("2026-01-01T02:00:00Z"));
    }

    @Test
    void aWorkflowWithoutAPublishedVersionHasNullThere() throws Exception {
        mvc.perform(post("/api/v1/workflows").header("Authorization", "Bearer " + admin).header("X-Workspace-Id", 1)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"draft","definition":{"schemaVersion":1,"tasks":[
                          {"id":"a","type":"text.transform","params":{"operation":"UPPERCASE","text":"hi"}}]}}"""))
                .andExpect(status().isCreated());
        JsonNode row = json(list("", admin, 1)).get(0);
        assertThat(row.path("latestVersion").asInt()).isEqualTo(1);
        assertThat(row.has("publishedVersion")).isTrue();
        assertThat(row.get("publishedVersion").isNull()).isTrue();
    }

    @Test
    void anEmptyWorkspaceGivesAnEmptyArray() throws Exception {
        list("", admin, 1).andExpect(jsonPath("$", hasSize(0))).andExpect(header().string("X-Total-Count", "0"));
        list("?page=0", admin, 1).andExpect(jsonPath("$", hasSize(0))).andExpect(header().string("X-Total-Count", "0"));
    }

    // --- pages ---------------------------------------------------------------------------------

    @Test
    void pagesTogetherAreTheFullListEvenWhenUpdateTimesAreEqual() throws Exception {
        insertWorkflows(1, 25);
        jdbc.update("UPDATE workflow_definitions SET updated_at = ?::timestamptz", UPDATED);
        List<Long> paged = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            JsonNode rows = json(list("?page=" + page + "&size=10", admin, 1)
                    .andExpect(header().string("X-Total-Count", "25")));
            assertThat(rows).hasSize(page < 2 ? 10 : 5);
            paged.addAll(ids(rows));
        }
        assertThat(paged).isEqualTo(ids(json(list("", admin, 1))))
                .isEqualTo(IntStream.rangeClosed(1, 25).mapToObj(i -> 26L - i).toList());
    }

    @Test
    void oneParameterIsEnoughAndAPagePastTheEndIsEmpty() throws Exception {
        insertWorkflows(1, 60);
        list("?page=0", admin, 1).andExpect(jsonPath("$", hasSize(50)));
        list("?page=1", admin, 1).andExpect(jsonPath("$", hasSize(10)));
        list("?size=7", admin, 1).andExpect(jsonPath("$", hasSize(7))).andExpect(jsonPath("$[0].name").value("wf 60"));
        list("?page=9", admin, 1).andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)))
                .andExpect(header().string("X-Total-Count", "60"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?page=-1", "?size=0", "?size=-5", "?size=101", "?page=x", "?page=2147483647&size=100",
            "?page=99999999999"})
    void invalidPagesAreRejected(String query) throws Exception {
        list(query, admin, 1).andExpect(status().isBadRequest());
    }

    // --- permissions ---------------------------------------------------------------------------

    @Test
    void everyRoleSeesOnlyItsOwnWorkspace() throws Exception {
        insertWorkflows(1, 3);
        String member = login("member@demo.local");
        String outsider = login("outsider@demo.local");
        for (String query : List.of("", "?page=0&size=2")) {
            list(query, member, 1).andExpect(status().isOk()).andExpect(header().string("X-Total-Count", "3"));
            list(query, outsider, 1).andExpect(status().isForbidden()).andExpect(header().doesNotExist("X-Total-Count"));
            list(query, outsider, 2).andExpect(jsonPath("$", hasSize(0))).andExpect(header().string("X-Total-Count", "0"));
        }
    }

    // --- helpers -------------------------------------------------------------------------------

    /** Workflows "wf from".."wf to" in workspace 1, a minute apart; v1 archived, v2 published, v3 a draft. */
    private void insertWorkflows(int from, int to) {
        jdbc.update("""
                INSERT INTO workflow_definitions (workspace_id, name, description, status, created_by, created_at, updated_at)
                SELECT 1, 'wf ' || i, 'about ' || i, 'ACTIVE', 1, ?::timestamptz, ?::timestamptz + i * interval '1 minute'
                FROM generate_series(?, ?) i""", UPDATED, UPDATED, from, to);
        jdbc.update("""
                INSERT INTO workflow_versions (workflow_id, version_number, definition_json, schema_version, status, created_by)
                SELECT w.id, v, '{}', 1, (ARRAY['ARCHIVED', 'PUBLISHED', 'DRAFT'])[v], 1
                FROM workflow_definitions w, generate_series(1, 3) v
                WHERE NOT EXISTS (SELECT 1 FROM workflow_versions old WHERE old.workflow_id = w.id)""");
    }

    private ResultActions list(String query, String token, long workspace) throws Exception {
        return mvc.perform(get("/api/v1/workflows" + query)
                .header("Authorization", "Bearer " + token).header("X-Workspace-Id", workspace));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return mapper.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static List<Long> ids(JsonNode rows) {
        List<Long> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.path("id").asLong()));
        return ids;
    }

    private String login(String email) throws Exception {
        String body = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readTree(body).path("token").asText();
    }
}
