package com.orchestrix.execution.engine;

import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;

/**
 * Re-runs a whole transaction when it lost an optimistic-lock race (e.g. a lease recovery
 * that raced with a lease renewal) or hit a lock timeout/deadlock. The action must be a call to a
 * @Transactional method, so each attempt starts a fresh transaction with fresh data.
 */
@Component
public class ConcurrencyRetry {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyRetry.class);
    private static final int MAX_ATTEMPTS = 3;

    public <T> T run(String operation, Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (OptimisticLockingFailureException | PessimisticLockingFailureException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                log.debug("{} hit a concurrent update (attempt {}), retrying", operation, attempt);
            }
        }
    }
}
