package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Login brute-force protection over HTTP (own Spring context, so other tests' logins are unaffected). */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "orchestrix.security.login.max-failures-per-account=3",
        "orchestrix.security.login.max-failures-per-ip=10"
})
class LoginThrottleIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;

    private static MockHttpServletRequestBuilder login(String email, String password, String ip) {
        return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                });
    }

    @Test
    void accountLocksAfterRepeatedFailuresEvenForTheRightPasswordThenOtherAccountsStillWork() throws Exception {
        for (int i = 0; i < 3; i++) {
            mvc.perform(login("member@demo.local", "guess-" + i, "10.0.0." + i)).andExpect(status().isUnauthorized());
        }

        String body = mvc.perform(login("member@demo.local", "orchestrix-demo", "10.0.0.99"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("Too many failed sign-in attempts").doesNotContain("member@demo.local");

        mvc.perform(login("admin@demo.local", "orchestrix-demo", "10.0.0.99")).andExpect(status().isOk());
    }

    @Test
    void guessesSentAtTheSameMomentDoNotPassTheLimit() throws Exception {
        List<Callable<Integer>> guesses = IntStream.range(0, 40).<Callable<Integer>>mapToObj(i -> () ->
                mvc.perform(login("operator@demo.local", "guess-" + i, "10.1.0." + i)).andReturn().getResponse().getStatus()).toList();
        List<Integer> answers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(40)) {
            for (Future<Integer> answer : threads.invokeAll(guesses)) {
                answers.add(answer.get());
            }
        }
        assertThat(answers).filteredOn(status -> status == 401).as("passwords that were checked").hasSize(3);
        assertThat(answers).filteredOn(status -> status == 429).hasSize(37);
    }

    @Test
    void oneIpSprayingManyAccountsIsBlocked() throws Exception {
        for (int i = 0; i < 10; i++) {
            mvc.perform(login("nobody" + i + "@demo.local", "x", "203.0.113.7")).andExpect(status().isUnauthorized());
        }
        mvc.perform(login("outsider@demo.local", "orchestrix-demo", "203.0.113.7")).andExpect(status().isTooManyRequests());
        mvc.perform(login("outsider@demo.local", "orchestrix-demo", "198.51.100.1")).andExpect(status().isOk());
    }
}
