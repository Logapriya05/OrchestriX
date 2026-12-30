package com.orchestrix.common.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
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

    @RestController
    static class DatabaseChoseADeadlockVictim {
        @GetMapping("/deadlock")
        String deadlock() {
            throw new CannotAcquireLockException("ERROR: deadlock detected; Process 17 waits for ShareLock");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new DatabaseIsDown(), new DatabaseChoseADeadlockVictim())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void aDeadlockIsAnsweredWith409BecauseTryingAgainIsSafe() throws Exception {
        mvc.perform(get("/deadlock")).andExpect(status().isConflict())
                .andExpect(content().string(Matchers.not(Matchers.containsString("ShareLock"))));
    }

    @Test
    void anUnreachableDatabaseIsAnsweredWith503AndNoDetails() throws Exception {
        mvc.perform(get("/anything")).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(content().string(Matchers.not(Matchers.containsString("db.internal"))));
    }
}
