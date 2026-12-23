package com.orchestrix.common.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class GlobalExceptionHandlerTest {

    @RestController
    static class DatabaseIsDown {
        @GetMapping("/anything")
        String anything() {
            throw new CannotCreateTransactionException("Connection to db.internal:5432 refused");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new DatabaseIsDown())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void anUnreachableDatabaseIsAnsweredWith503AndNoDetails() throws Exception {
        mvc.perform(get("/anything")).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(content().string(Matchers.not(Matchers.containsString("db.internal"))));
    }
}
