package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/** Checking a password is slow on purpose, so a sign-in must not keep a database connection while it runs. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "orchestrix.security.login.max-failures-per-account=100",
        "orchestrix.security.login.max-failures-per-ip=100"
})
class LoginConnectionIT extends IntegrationTestBase {

    private static final String PASSWORD = "orchestrix-demo";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired HikariDataSource pool;
    @MockitoSpyBean PasswordEncoder passwords;

    private MockHttpServletResponse login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")).andReturn().getResponse();
    }

    /**
     * Six sign-ins, three times the pool size, are all stopped inside the password check. They can only get there
     * together if none of them holds a connection, and then other requests are still served.
     */
    @Test
    void signInsWaitingForThePasswordCheckLeaveThePoolFree() throws Exception {
        String token = mapper.readTree(login("admin@demo.local", PASSWORD).getContentAsString()).get("token").asText();

        List<String[]> attempts = List.of(
                new String[] {"admin@demo.local", PASSWORD}, new String[] {"member@demo.local", PASSWORD},
                new String[] {"admin@demo.local", "wrong"}, new String[] {"member@demo.local", "wrong"},
                new String[] {"nobody@demo.local", PASSWORD}, new String[] {"nobody@demo.local", "wrong"});
        CountDownLatch checking = new CountDownLatch(attempts.size());
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            checking.countDown();
            finish.await(30, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(passwords).matches(any(), any());

        List<Integer> answers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(attempts.size())) {
            List<Future<Integer>> signIns = attempts.stream()
                    .map(a -> threads.submit(() -> login(a[0], a[1]).getStatus())).toList();
            try {
                assertThat(checking.await(10, TimeUnit.SECONDS))
                        .as("all sign-ins reach the password check; %d did not", checking.getCount()).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).as("connections in use").isZero();
                mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
            } finally {
                finish.countDown();
            }
            for (Future<Integer> signIn : signIns) {
                answers.add(signIn.get());
            }
        }
        assertThat(answers).containsExactly(200, 200, 401, 401, 401, 401);
    }

    @Test
    void theAnswerStillHoldsTheUserAndTheirWorkspaces() throws Exception {
        JsonNode body = mapper.readTree(login(" ADMIN@demo.local ", PASSWORD).getContentAsString());

        assertThat(body.get("expiresAt").asText()).isNotBlank();
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + body.get("token").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("admin@demo.local"))
                .andExpect(result -> assertThat(mapper.readTree(result.getResponse().getContentAsString()))
                        .isEqualTo(body.get("user")));
        assertThat(body.at("/user/workspaces/0/role").asText()).isEqualTo("ADMIN");
        assertThat(body.at("/user/workspaces/0/name").asText()).isNotEqualTo("?").isNotBlank();
    }

    @Test
    void aDisabledAccountGetsTheSameAnswerAsAWrongPassword() throws Exception {
        MockHttpServletResponse wrongPassword = login("member@demo.local", "wrong");
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE email = 'member@demo.local'");
        try {
            MockHttpServletResponse disabled = login("member@demo.local", PASSWORD);

            assertThat(disabled.getStatus()).isEqualTo(401);
            assertThat(disabled.getContentAsString()).isEqualTo(wrongPassword.getContentAsString());
        } finally {
            jdbc.update("UPDATE users SET status = 'ACTIVE' WHERE email = 'member@demo.local'");
        }
    }
}
