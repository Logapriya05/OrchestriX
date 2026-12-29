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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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
 * It is also behind: V11 and V12 are older than the applied V100 and must still be applied.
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
                .endsWith("10", "100", "11", "12");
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

    @Test
    @Order(3)
    void theStatementInTheReadmeShutsTheDemoAccountsOut() throws Exception {
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE email IN ('admin@demo.local', 'member@demo.local', 'outsider@demo.local')");

        for (String email : new String[] {"admin@demo.local", "member@demo.local", "outsider@demo.local"}) {
            mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}"))
                    .andExpect(status().isUnauthorized());
        }
    }
}
