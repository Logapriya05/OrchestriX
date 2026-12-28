package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.workflow.WorkflowService;
import com.orchestrix.workflow.spec.WorkflowSpecParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Workflow versions: two requests at the same moment, the size limit, and what the detail request returns. */
@AutoConfigureMockMvc
class WorkflowVersionIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired WorkflowService workflows;
    @Autowired PlatformTransactionManager transactions;

    private final ExecutorService otherUser = Executors.newSingleThreadExecutor();
    private String admin;

    @BeforeEach
    void signIn() throws Exception {
        admin = login("admin@demo.local");
    }

    @AfterEach
    void stopOtherUser() {
        otherUser.shutdownNow();
    }

    // --- validate and publish at the same moment -----------------------------------------------

    @Test
    void validatingDuringAPublishDoesNotUndoIt() throws Exception {
        long id = workflows.create(ADMIN, "race", null, small("one")).id();

        Future<?> publish = whileFirstTransactionIsOpen(
                () -> workflows.validate(ADMIN, id, 1), () -> workflows.publish(ADMIN, id, 1));

        publish.get(10, TimeUnit.SECONDS);
        assertThat(storedStatuses(id)).containsExactly("PUBLISHED");
        assertThat(jdbc.queryForObject("SELECT published_at FROM workflow_versions WHERE workflow_id = ?",
                Object.class, id)).isNotNull();
    }

    @Test
    void validatingDuringAPublishDoesNotLeaveTheWorkflowWithoutAPublishedVersion() throws Exception {
        long id = workflows.create(ADMIN, "race", null, small("one")).id();
        workflows.publish(ADMIN, id, 1);
        workflows.addVersion(ADMIN, id, small("two"));

        Future<?> publish = whileFirstTransactionIsOpen(
                () -> workflows.validate(ADMIN, id, 2), () -> workflows.publish(ADMIN, id, 2));

        publish.get(10, TimeUnit.SECONDS);
        assertThat(storedStatuses(id)).containsExactly("ARCHIVED", "PUBLISHED");
    }

    // --- size limit ----------------------------------------------------------------------------

    @Test
    void aDefinitionOverTheLimitIsRefusedWhenAWorkflowIsCreated() throws Exception {
        send("/api/v1/workflows", Map.of("name", "big", "definition", ofSize(WorkflowSpecParser.MAX_DEFINITION_CHARS + 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("64000 characters")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_definitions", Long.class)).isZero();
    }

    @Test
    void aDefinitionOverTheLimitIsRefusedAsANewVersion() throws Exception {
        long id = workflows.create(ADMIN, "grows", null, small("one")).id();
        send("/api/v1/workflows/" + id + "/versions",
                Map.of("definition", ofSize(WorkflowSpecParser.MAX_DEFINITION_CHARS + 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("64000 characters")));
        assertThat(storedStatuses(id)).hasSize(1);
    }

    /** PostgreSQL returns stored JSON with extra spaces, so the text read back is longer than what was accepted. */
    @Test
    void aDefinitionOfExactlyTheLimitCanBeValidatedPublishedAndRun() throws Exception {
        long id = idOf(send("/api/v1/workflows",
                Map.of("name", "exact", "definition", ofSize(WorkflowSpecParser.MAX_DEFINITION_CHARS)))
                .andExpect(status().isCreated()));
        assertThat(jdbc.queryForObject("SELECT length(definition_json::text) FROM workflow_versions", Integer.class))
                .isGreaterThan(WorkflowSpecParser.MAX_DEFINITION_CHARS);
        assertUsable(id);
    }

    /** Drafts above the limit could be stored before the limit was checked on creation. They keep working. */
    @Test
    void aLargerDraftStoredEarlierCanStillBeValidatedPublishedAndRun() throws Exception {
        long id = workflows.create(ADMIN, "old", null, small("one")).id();
        jdbc.update("UPDATE workflow_versions SET definition_json = ?::jsonb WHERE workflow_id = ?",
                mapper.writeValueAsString(ofSize(70_000)), id);
        assertUsable(id);
    }

    private void assertUsable(long id) throws Exception {
        String path = "/api/v1/workflows/" + id;
        send(path + "/validate", Map.of()).andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(true));
        send(path + "/publish", Map.of()).andExpect(status().isOk());
        send(path + "/executions", Map.of()).andExpect(status().isCreated());
    }

    // --- detail and single version -------------------------------------------------------------

    @Test
    void theDetailListsEveryVersionWithoutItsDefinition() throws Exception {
        long id = workflows.create(ADMIN, "many", null, ofSize(60_000)).id();
        for (int i = 0; i < 4; i++) {
            workflows.addVersion(ADMIN, id, ofSize(60_000));
        }
        String body = fetch("/api/v1/workflows/" + id).andExpect(status().isOk())
                .andExpect(jsonPath("$.versions", hasSize(5)))
                .andExpect(jsonPath("$.versions[0].versionNumber").value(5))
                .andExpect(jsonPath("$.versions[0].status").value("DRAFT"))
                .andExpect(jsonPath("$.versions[0].createdAt").exists())
                .andExpect(jsonPath("$.versions[*].definition", hasSize(0)))
                .andReturn().getResponse().getContentAsString();
        assertThat(body.length()).isLessThan(5_000);
    }

    @Test
    void oneVersionIsReturnedWithItsDefinition() throws Exception {
        long id = workflows.create(ADMIN, "single", null, small("one")).id();
        workflows.addVersion(ADMIN, id, small("two"));
        String versions = "/api/v1/workflows/" + id + "/versions/";

        fetch(versions + 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.versionNumber").value(1))
                .andExpect(jsonPath("$.definition.tasks[0].params.text").value("one"));
        fetch(versions + 2).andExpect(jsonPath("$.definition.tasks[0].params.text").value("two"));
        fetch(versions + 3).andExpect(status().isNotFound());
        assertThatThrownBy(() -> workflows.getVersion(OUTSIDER, id, 1)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // --- same name at the same moment ----------------------------------------------------------

    @Test
    void theSecondOfTwoSimultaneousCreationsWithOneNameGetsAConflict() throws Exception {
        Future<ResultActions> second = whileFirstTransactionIsOpen(
                () -> workflows.create(ADMIN, "twin", null, small("one")),
                () -> send("/api/v1/workflows", Map.of("name", "twin", "definition", small("two"))));

        second.get(10, TimeUnit.SECONDS).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("A workflow named 'twin' already exists in this workspace"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_definitions", Long.class)).isEqualTo(1);
    }

    @Test
    void otherDatabaseErrorsAreNotReportedAsANameConflict() {
        // No such user, so the foreign key on created_by fails, not the unique name.
        WorkspaceContext unknownUser = new WorkspaceContext(1L, 999L, WorkspaceRole.ADMIN);
        assertThatThrownBy(() -> workflows.create(unknownUser, "orphan", null, small("one")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // --- helpers -------------------------------------------------------------------------------

    /**
     * Runs {@code first} but keeps its transaction open until {@code second}, on another connection, has either
     * finished or is waiting for a database lock. Then commits. This gives the same overlap on every run.
     */
    private <T> Future<T> whileFirstTransactionIsOpen(Callable<?> first, Callable<T> second) {
        return new TransactionTemplate(transactions).execute(tx -> {
            call(first);
            Future<T> running = otherUser.submit(second);
            long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!running.isDone() && !someoneWaitsForALock()) {
                assertThat(System.nanoTime()).as("the second request neither finished nor waited").isLessThan(giveUp);
                call(() -> {
                    Thread.sleep(10);
                    return null;
                });
            }
            return running;
        });
    }

    private boolean someoneWaitsForALock() {
        // In its own transaction: PostgreSQL shows one transaction the same activity snapshot every time.
        TransactionTemplate separate = new TransactionTemplate(transactions);
        separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return Boolean.TRUE.equals(separate.execute(tx -> jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database())",
                Boolean.class)));
    }

    private static void call(Callable<?> action) {
        try {
            action.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> storedStatuses(long workflowId) {
        return jdbc.queryForList("SELECT status FROM workflow_versions WHERE workflow_id = ? ORDER BY version_number",
                String.class, workflowId);
    }

    private JsonNode small(String text) {
        return definition(List.of(text));
    }

    /** A valid definition whose compact JSON has exactly this many characters, using texts of at most 5,000. */
    private JsonNode ofSize(int characters) {
        List<String> texts = new ArrayList<>();
        int tasks = characters / 5_000 + 1;
        for (int i = 0; i < tasks; i++) {
            texts.add("x");
        }
        int missing = characters - definition(texts).toString().length();
        for (int i = 0; i < tasks; i++) {
            texts.set(i, "x".repeat(1 + missing / tasks + (i < missing % tasks ? 1 : 0)));
        }
        JsonNode result = definition(texts);
        assertThat(result.toString()).hasSize(characters);
        return result;
    }

    private JsonNode definition(List<String> texts) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            tasks.add(Map.of("id", "t" + i, "type", "text.transform",
                    "params", Map.of("operation", "TRIM", "text", texts.get(i))));
        }
        return mapper.valueToTree(Map.of("schemaVersion", 1, "tasks", tasks));
    }

    private ResultActions send(String path, Object body) throws Exception {
        return mvc.perform(post(path).header("Authorization", "Bearer " + admin).header("X-Workspace-Id", 1)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
    }

    private ResultActions fetch(String path) throws Exception {
        return mvc.perform(get(path).header("Authorization", "Bearer " + admin).header("X-Workspace-Id", 1));
    }

    private static long idOf(ResultActions created) throws Exception {
        return ((Number) JsonPath.read(created.andReturn().getResponse().getContentAsString(), "$.id")).longValue();
    }

    private String login(String email) throws Exception {
        String body = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }
}
