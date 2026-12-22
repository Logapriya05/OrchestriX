package com.orchestrix.execution.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Task state machine. Every change of TaskExecution.status goes through {@link #canTransitionTo},
 * so an illegal jump (e.g. BLOCKED -> RUNNING, or SUCCEEDED -> anything) fails loudly.
 *
 * <pre>
 * BLOCKED --deps succeeded--> READY ---claim---> RUNNING --ok--> SUCCEEDED
 *    |                          ^                   |--retryable error--> RETRY_WAIT --claim--> RUNNING
 *    +--needs approval--> WAITING_FOR_APPROVAL      |--permanent error / attempts used up--> FAILED
 *                           |--approved--> READY    +--lease expired, attempts used up--> TIMED_OUT
 *                           +--rejected / expired--> FAILED
 * Non-running tasks can be CANCELLED. FAILED/TIMED_OUT/CANCELLED -> BLOCKED only by an operator retry.
 * </pre>
 */
public enum TaskStatus {
    BLOCKED, READY, RUNNING, WAITING_FOR_APPROVAL, RETRY_WAIT, SUCCEEDED, FAILED, CANCELLED, TIMED_OUT;

    private static final Map<TaskStatus, Set<TaskStatus>> ALLOWED = Map.of(
            BLOCKED, EnumSet.of(READY, WAITING_FOR_APPROVAL, CANCELLED),
            WAITING_FOR_APPROVAL, EnumSet.of(READY, FAILED, CANCELLED),
            READY, EnumSet.of(RUNNING, CANCELLED),
            RUNNING, EnumSet.of(SUCCEEDED, FAILED, RETRY_WAIT, TIMED_OUT),
            RETRY_WAIT, EnumSet.of(RUNNING, CANCELLED),
            SUCCEEDED, EnumSet.noneOf(TaskStatus.class),
            FAILED, EnumSet.of(BLOCKED),
            CANCELLED, EnumSet.of(BLOCKED),
            TIMED_OUT, EnumSet.of(BLOCKED));

    public boolean canTransitionTo(TaskStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == TIMED_OUT;
    }

    /** Statuses that mean "work is still happening or about to happen" for this execution. */
    public boolean isActive() {
        return this == READY || this == RUNNING || this == RETRY_WAIT;
    }
}
