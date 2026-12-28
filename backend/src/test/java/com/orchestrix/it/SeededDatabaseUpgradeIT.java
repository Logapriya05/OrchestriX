package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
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
 * It is also one migration behind, because V11 is older than the applied V100 and must still be applied.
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

    static String accountsBefore;

    /** Not @ServiceConnection: the old state has to be in place before the application connects. */
    @DynamicPropertySource
    static void createTheOldDatabase(DynamicPropertyRegistry registry) throws SQLException {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target("10").load().migrate();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/seed").ignoreMigrationPatterns("*:missing").load().migrate();
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery(ACCOUNTS)) {
            row.next();
            accountsBefore = row.getString(1);
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Order(1)
    void startsAppliesNewMigrationsAndLeavesExistingAccountsAlone() throws Exception {
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .endsWith("10", "100", "11");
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

    @Test
    @Order(2)
    void theStatementInTheReadmeShutsTheDemoAccountsOut() throws Exception {
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE email IN ('admin@demo.local', 'member@demo.local', 'outsider@demo.local')");

        for (String email : new String[] {"admin@demo.local", "member@demo.local", "outsider@demo.local"}) {
            mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"" + email + "\",\"password\":\"orchestrix-demo\"}"))
                    .andExpect(status().isUnauthorized());
        }
    }
}
