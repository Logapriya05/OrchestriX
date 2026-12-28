package com.orchestrix.it;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** A private server with sign-up switched off is not a demo, so its sign-in page must not offer demo logins. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "orchestrix.security.self-service=false")
class SignUpOffIT extends IntegrationTestBase {

    @Autowired MockMvc mvc;

    @Test
    void switchingSignUpOffDoesNotAdvertiseDemoAccounts() throws Exception {
        mvc.perform(get("/api/v1/auth/options")).andExpect(status().isOk())
                .andExpect(jsonPath("$.selfService").value(false))
                .andExpect(jsonPath("$.demoAccountsEnabled").value(false));
    }
}
