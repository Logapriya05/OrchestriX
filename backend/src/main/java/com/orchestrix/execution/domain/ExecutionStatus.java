package com.orchestrix.execution.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** Workflow execution state machine (see TaskStatus for the task-level one). */
public enum ExecutionStatus {
    PENDING, RUNNING, WAITING_FOR_APPROVAL, COMPLETED, FAILED, CANCELLED, TIMED_OUT;

    private static final Map<ExecutionStatus, Set<ExecutionStatus>> ALLOWED = Map.of(
            PENDING, EnumSet.of(RUNNING, CANCELLED),
            RUNNING, EnumSet.of(WAITING_FOR_APPROVAL, COMPLETED, FAILED, CANCELLED, TIMED_OUT),
            WAITING_FOR_APPROVAL, EnumSet.of(RUNNING, COMPLETED, FAILED, CANCELLED, TIMED_OUT),
            COMPLETED, EnumSet.noneOf(ExecutionStatus.class),
            FAILED, EnumSet.of(RUNNING),      // operator retry
            CANCELLED, EnumSet.noneOf(ExecutionStatus.class),
            TIMED_OUT, EnumSet.of(RUNNING));  // operator retry

    public boolean canTransitionTo(ExecutionStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED || this == TIMED_OUT;
    }

    /** New tasks may only be scheduled while the execution is in one of these states. */
    public boolean isSchedulable() {
        return this == RUNNING || this == WAITING_FOR_APPROVAL;
    }
}
