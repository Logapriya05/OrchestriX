package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What the 409 of GlobalExceptionHandler promises: nothing of the refused request was stored, so trying again is safe. */
@Timeout(60)
class DatabaseConflictIT extends IntegrationTestBase {

    @Autowired PlatformTransactionManager transactions;

    @AfterEach
    void putTheNamesBack() { // other tests share these accounts
        update(1, "Demo Admin");
        update(2, "Demo Member");
    }

    @Test
    void theVictimOfARealDeadlockIsAConflictAndLeavesNothingBehind() throws Exception {
        CyclicBarrier bothHoldTheirFirstRow = new CyclicBarrier(2);
        List<RuntimeException> refused = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(2)) {
            List<Future<?>> both = List.of(
                    threads.submit(() -> rename(1, 2, "first", bothHoldTheirFirstRow)),
                    threads.submit(() -> rename(2, 1, "second", bothHoldTheirFirstRow)));
            for (Future<?> one : both) {
                if (one.get() instanceof RuntimeException e) {
                    refused.add(e);
                }
            }
        }
        // PostgreSQL ends exactly one of the two, and Spring reports it as the type that is answered with 409.
        assertThat(refused).singleElement().isInstanceOf(ConcurrencyFailureException.class);
        // Both rows have the name of the other request: the first row of the refused one was rolled back.
        assertThat(names()).isIn(List.of("first", "first"), List.of("second", "second"));
    }

    private RuntimeException rename(long firstId, long secondId, String name, CyclicBarrier barrier) {
        try {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                update(firstId, name);
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                update(secondId, name);
            });
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    private void update(long userId, String name) {
        jdbc.update("UPDATE users SET display_name = ? WHERE id = ?", name, userId);
    }

    private List<String> names() {
        return jdbc.queryForList("SELECT display_name FROM users WHERE id IN (1, 2) ORDER BY id", String.class);
    }
}
