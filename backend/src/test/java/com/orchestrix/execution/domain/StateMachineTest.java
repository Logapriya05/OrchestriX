package com.orchestrix.execution.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class StateMachineTest {

    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private TaskExecution newTask() {
        return new TaskExecution(1L, "a", "text.transform", "{}", false, 3, now);
    }

    @Test
    void blockedTaskCannotJumpStraightToRunningOrSucceeded() {
        assertThat(TaskStatus.BLOCKED.canTransitionTo(TaskStatus.RUNNING)).isFalse();
        TaskExecution task = newTask();
        assertThatThrownBy(() -> task.succeed("{}", now)).isInstanceOf(IllegalTransitionException.class);
    }

    @Test
    void succeededIsFinal() {
        for (TaskStatus next : TaskStatus.values()) {
            assertThat(TaskStatus.SUCCEEDED.canTransitionTo(next)).isFalse();
        }
    }

    @Test
    void runningTaskCannotBeCancelledDirectly() {
        // Cooperative cancellation: a running task finishes and records its real outcome.
        assertThat(TaskStatus.RUNNING.canTransitionTo(TaskStatus.CANCELLED)).isFalse();
    }

    @Test
    void approvalGateOnlyOpensToReadyOrFails() {
        TaskExecution task = newTask();
        task.awaitApproval();
        assertThat(TaskStatus.WAITING_FOR_APPROVAL.canTransitionTo(TaskStatus.RUNNING)).isFalse();
        task.markReady();
        assertThat(task.getStatus()).isEqualTo(TaskStatus.READY);
    }

    @Test
    void operatorRetryResetsFailedTaskWithFreshBudget() {
        TaskExecution task = newTask();
        task.cancel(now);
        task.resetForRetry();
        assertThat(task.getStatus()).isEqualTo(TaskStatus.BLOCKED);
        assertThat(task.getAttemptCount()).isZero();
    }

    @Test
    void executionTerminalStatesAndRetry() {
        assertThat(ExecutionStatus.COMPLETED.canTransitionTo(ExecutionStatus.RUNNING)).isFalse();
        assertThat(ExecutionStatus.CANCELLED.canTransitionTo(ExecutionStatus.RUNNING)).isFalse();
        assertThat(ExecutionStatus.FAILED.canTransitionTo(ExecutionStatus.RUNNING)).isTrue();
        assertThat(ExecutionStatus.CANCELLED.isSchedulable()).isFalse();

        WorkflowExecution execution = new WorkflowExecution(1L, 1L, 1L, 1L, null, now, now.plusSeconds(60), null, null, null);
        execution.transitionTo(ExecutionStatus.RUNNING, now);
        execution.transitionTo(ExecutionStatus.COMPLETED, now);
        assertThat(execution.getCompletedAt()).isEqualTo(now);
        assertThatThrownBy(() -> execution.transitionTo(ExecutionStatus.FAILED, now))
                .isInstanceOf(IllegalTransitionException.class);
    }
}
