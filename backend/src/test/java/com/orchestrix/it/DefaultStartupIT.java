package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A start on an empty database with the shipped settings: no profile and no Flyway override, which is why
 * this class does not extend IntegrationTestBase.
 */
@SpringBootTest(properties = "orchestrix.worker.enabled=false")
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DefaultStartupIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Order(1)
    void createsTheSchemaButNoAccounts() throws Exception {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM workspaces", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE script LIKE '%seed%' OR script LIKE '%sample%'", Integer.class)).isZero();
        for (String email : new String[] {"admin@demo.local", "member@demo.local", "outsider@demo.local"}) {
            mvc.perform(login(email, "orchestrix-demo")).andExpect(status().isUnauthorized());
        }
        mvc.perform(get("/api/v1/auth/options")).andExpect(jsonPath("$.selfService").value(true))
                .andExpect(jsonPath("$.demoAccountsEnabled").value(false));
    }

    @Test
    @Order(2)
    void aNewPersonCanRegisterAndSignIn() throws Exception {
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).content("""
                {"email":"first@example.com","password":"a long enough password","displayName":"First"}"""))
                .andExpect(status().isCreated());

        String body = mvc.perform(login("first@example.com", "a long enough password")).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.workspaces[0].role").value("ADMIN")).andReturn().getResponse().getContentAsString();
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + JsonPath.read(body, "$.token")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.email").value("first@example.com"));
    }

    /** Runs after the registration above: the seed's fixed ids collide with it. */
    @Test
    @Order(3)
    void switchingTheSeedOnLaterFailsWithoutChangingExistingAccounts() throws Exception {
        String usersBefore = users();
        Flyway withSeed = Flyway.configure().dataSource(jdbc.getDataSource()).outOfOrder(true)
                .locations("classpath:db/migration", "classpath:db/seed").load();

        assertThatThrownBy(withSeed::migrate).isInstanceOf(FlywayException.class).hasMessageContaining("V100__demo_seed.sql");

        assertThat(users()).isEqualTo(usersBefore);
        // The failed attempt left nothing behind that would block the next normal start.
        Flyway.configure().dataSource(jdbc.getDataSource()).outOfOrder(true).locations("classpath:db/migration").load().migrate();
        mvc.perform(login("first@example.com", "a long enough password")).andExpect(status().isOk());
    }

    private String users() {
        return jdbc.queryForObject("SELECT string_agg(u::text, '|' ORDER BY id) FROM users u", String.class);
    }

    private static MockHttpServletRequestBuilder login(String email, String password) {
        return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
    }
}
