package com.orchestrix.common.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import java.util.List;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.CannotSerializeTransactionException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.UncategorizedSQLException;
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

    /** Fails with the exception of the test. */
    @RestController
    static class Fails {
        static RuntimeException with;

        @GetMapping("/fails")
        String fails() {
            throw with;
        }
    }

    static List<RuntimeException> conflicts() {
        return List.of(new OptimisticLockingFailureException("version"), new CannotAcquireLockException("deadlock"),
                new PessimisticLockingFailureException("lock"), new CannotSerializeTransactionException("serialize"));
    }

    static List<RuntimeException> otherDatabaseFailures() {
        return List.of(new DataIntegrityViolationException("constraint"), new DuplicateKeyException("key"),
                new QueryTimeoutException("slow"), new BadSqlGrammarException("task", "SELEC 1", new SQLException("syntax")),
                new UncategorizedSQLException("task", "SELECT 1", new SQLException("unknown")));
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new DatabaseIsDown(), new DatabaseChoseADeadlockVictim(), new Fails())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void aDeadlockIsAnsweredWith409BecauseTryingAgainIsSafe() throws Exception {
        mvc.perform(get("/deadlock")).andExpect(status().isConflict())
                .andExpect(content().string(Matchers.not(Matchers.containsString("ShareLock"))));
    }

    @ParameterizedTest
    @MethodSource("conflicts")
    void lockConflictsAreAnsweredWith409(RuntimeException conflict) throws Exception {
        Fails.with = conflict;
        mvc.perform(get("/fails")).andExpect(status().isConflict());
    }

    @ParameterizedTest
    @MethodSource("otherDatabaseFailures")
    void otherDatabaseFailuresAreNotCalledAConflict(RuntimeException failure) throws Exception {
        Fails.with = failure;
        mvc.perform(get("/fails")).andExpect(status().isInternalServerError());
    }

    @Test
    void anUnreachableDatabaseIsAnsweredWith503AndNoDetails() throws Exception {
        mvc.perform(get("/anything")).andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(content().string(Matchers.not(Matchers.containsString("db.internal"))));
    }
}
