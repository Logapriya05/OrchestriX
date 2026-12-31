package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A database from before ADR-035, when the seed was loaded by default, started with today's default settings.
 * It is also behind: V11 to V13 are older than the applied V100 and must still be applied.
 */
@SpringBootTest(properties = "orchestrix.worker.enabled=false")
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SeededDatabaseUpgradeIT {

    private static final String ACCOUNTS = """
            SELECT (SELECT string_agg(u::text, '|' ORDER BY u.id) FROM users u) || ' / '
                || (SELECT string_agg(w::text, '|' ORDER BY w.id) FROM workspaces w) || ' / '
                || (SELECT string_agg(m::text, '|' ORDER BY m.workspace_id, m.user_id) FROM workspace_members m)""";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String AI_REQUESTS = "SELECT string_agg(r::text, '|' ORDER BY r.id) FROM ai_requests r";

    static String accountsBefore;
    static String aiRequestsBefore;

    /** Not @ServiceConnection: the old state has to be in place before the application connects. */
    @DynamicPropertySource
    static void createTheOldDatabase(DynamicPropertyRegistry registry) throws SQLException {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target("10").load().migrate();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/seed").ignoreMigrationPatterns("*:missing").load().migrate();
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    INSERT INTO ai_requests (workspace_id, requested_by, provider, model, prompt_version, latency_ms, estimated_cost, status, error_category)
                    VALUES (1, 1, 'test', 'old', 'v1', 5, 0.25, 'SUCCESS', NULL), (1, 1, 'test', 'old', 'v1', 6, 0.50, 'ERROR', 'TIMEOUT')""");
            // Version 2 was published by the member; the later changes of the schedule count, not the first one.
            statement.execute("""
                    INSERT INTO workflow_definitions (id, workspace_id, name, status, created_by) VALUES (900, 1, 'old', 'ACTIVE', 1);
                    INSERT INTO workflow_versions (workflow_id, version_number, definition_json, schema_version, status, created_by)
                    VALUES (900, 1, '{}', 1, 'ARCHIVED', 1), (900, 2, '{}', 1, 'PUBLISHED', 1), (900, 3, '{}', 1, 'DRAFT', 1);
                    INSERT INTO workflow_schedules (id, workspace_id, workflow_id, cron_expression, timezone, enabled, created_by)
                    VALUES (900, 1, 900, '0 9 * * *', 'UTC', false, 1), (901, 1, 900, '0 9 * * *', 'UTC', false, 1);
                    INSERT INTO audit_events (workspace_id, actor_type, actor_id, action, resource_type, resource_id, metadata) VALUES
                    (1, 'USER', 2, 'WORKFLOW_PUBLISHED', 'WORKFLOW', 900, '{"versionNumber": 2}'),
                    (1, 'USER', 1, 'SCHEDULE_UPDATED', 'SCHEDULE', 900, '{}'),
                    (1, 'USER', 2, 'SCHEDULE_UPDATED', 'SCHEDULE', 900, '{}')""");
            // Run 900 waits for an approval. The member changed its schedule before it started, the admin only afterwards.
            // The admin rejected it, the member and then the outsider overruled that.
            // Run 901 was rejected and retried by the same person, which overrules nobody. Run 902 is over.
            statement.execute("""
                    INSERT INTO workflow_schedules (id, workspace_id, workflow_id, cron_expression, timezone, enabled, created_by)
                    VALUES (902, 1, 900, '0 9 * * *', 'UTC', false, 1);
                    INSERT INTO workflow_executions (id, workspace_id, workflow_id, workflow_version_id, requested_by, status, created_at, deadline_at, schedule_id)
                    SELECT r.id, 1, 900, v.id, 1, r.status, now() - interval '3 hours', now() + interval '1 day', 902
                    FROM (VALUES (900, 'WAITING_FOR_APPROVAL'), (901, 'FAILED'), (902, 'COMPLETED')) r(id, status),
                         workflow_versions v WHERE v.workflow_id = 900 AND v.version_number = 2;
                    INSERT INTO task_executions (id, execution_id, task_key, task_type, input_json, status, max_attempts)
                    VALUES (900, 900, 'a', 'x', '{}', 'WAITING_FOR_APPROVAL', 1), (901, 901, 'a', 'x', '{}', 'FAILED', 1);
                    INSERT INTO approval_requests (workspace_id, execution_id, task_execution_id, requested_by, status, decided_by, decided_at) VALUES
                    (1, 900, 900, 1, 'REJECTED', 1, now() - interval '2 hours'), (1, 901, 901, 1, 'REJECTED', 2, now() - interval '2 hours');
                    INSERT INTO audit_events (workspace_id, actor_type, actor_id, action, resource_type, resource_id, execution_id, created_at) VALUES
                    (1, 'USER', 2, 'SCHEDULE_UPDATED', 'SCHEDULE', 902, NULL, now() - interval '4 hours'),
                    (1, 'USER', 1, 'SCHEDULE_UPDATED', 'SCHEDULE', 902, NULL, now() - interval '1 hour'),
                    (1, 'USER', 2, 'EXECUTION_RETRIED', 'EXECUTION', 900, 900, now() - interval '1 hour'),
                    (1, 'USER', 3, 'EXECUTION_RETRIED', 'EXECUTION', 900, 900, now() - interval '30 minutes'),
                    (1, 'USER', 2, 'EXECUTION_RETRIED', 'EXECUTION', 901, 901, now() - interval '1 hour')""");
            aiRequestsBefore = read(statement, AI_REQUESTS);
            accountsBefore = read(statement, ACCOUNTS);
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private static String read(Statement statement, String sql) throws SQLException {
        try (ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Order(1)
    void startsAppliesNewMigrationsAndLeavesExistingAccountsAlone() throws Exception {
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .endsWith("10", "100", "11", "12", "13");
        assertThat(accountsBefore).contains("admin@demo.local");
        assertThat(jdbc.queryForObject(ACCOUNTS, String.class)).isEqualTo(accountsBefore);

        String body = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@demo.local\",\"password\":\"orchestrix-demo\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mvc.perform(get("/api/v1/workflows").header("Authorization", "Bearer " + JsonPath.read(body, "$.token"))
                        .header("X-Workspace-Id", "1"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + JsonPath.read(body, "$.token")))
                .andExpect(jsonPath("$.workspaces[0].role").value("ADMIN"));
    }

    /** V12 widens the allowed statuses of an AI call. */
    @Test
    @Order(2)
    void existingAiCallsAreKeptAndOnlyKnownStatusesAreAccepted() {
        assertThat(aiRequestsBefore).contains("SUCCESS").contains("TIMEOUT");
        assertThat(jdbc.queryForObject(AI_REQUESTS, String.class)).isEqualTo(aiRequestsBefore);

        String insert = "INSERT INTO ai_requests (workspace_id, requested_by, provider, model, prompt_version, latency_ms, status) "
                + "VALUES (1, 1, 'test', 'new', 'v1', 0, ?)";
        assertThat(jdbc.update(insert, "PENDING")).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(insert, "UNKNOWN")).isInstanceOf(DataIntegrityViolationException.class);
    }

    /** V13 fills in what the audit trail knows, so the approval rule also covers versions and schedules from before it. */
    @Test
    @Order(3)
    void whoPublishedAndWhoChangedAScheduleComesFromTheAuditTrail() {
        assertThat(jdbc.queryForList("SELECT published_by FROM workflow_versions WHERE workflow_id = 900 ORDER BY version_number", Long.class))
                .containsExactly(null, 2L, null);
        assertThat(jdbc.queryForList("SELECT updated_by FROM workflow_schedules WHERE id >= 900 ORDER BY id", Long.class))
                .containsExactly(2L, null, 1L);
        assertThat(jdbc.queryForList("SELECT execution_id || ' ' || user_id || ' ' || reason FROM approval_exclusions", String.class))
                .containsExactlyInAnyOrder("900 2 SCHEDULE_CHANGED", "900 2 REJECTION_OVERRULED", "900 3 REJECTION_OVERRULED", "901 2 SCHEDULE_CHANGED");
    }

    @Test
    @Order(4)
    void theStatementInTheReadmeShutsTheDemoAccountsOut() throws Exception {
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE email IN ('admin@demo.local', 'member@demo.local', 'outsider@demo.local')");

        for (String email : new String[] {"admin@demo.local", "member@demo.local", "outsider@demo.local"}) {
            mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}"))
                    .andExpect(status().isUnauthorized());
        }
    }
}
