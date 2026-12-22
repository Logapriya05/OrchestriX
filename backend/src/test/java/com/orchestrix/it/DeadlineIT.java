package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionDtos.TimelineEntry;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.ClaimedTask;
import com.orchestrix.execution.engine.DeadlineJob;
import com.orchestrix.execution.engine.ExecutionEngine;
import com.orchestrix.execution.engine.TaskClaimer;
import com.orchestrix.execution.engine.TaskOutcome;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.workflow.WorkflowService;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** Overall run timeout and approval expiry. Tests move a limit into the past instead of waiting. */
@TestPropertySource(properties = {
        "orchestrix.limits.execution-timeout=2h",
        "orchestrix.limits.approval-timeout=30m"
})
class DeadlineIT extends IntegrationTestBase {

    private static final String TWO_STEPS = """
            [{"id":"first","type":"text.transform","params":{"operation":"TRIM","text":" a "}},
             {"id":"second","type":"text.transform","params":{"operation":"TRIM","inputFrom":"first"},"dependsOn":["first"]}]""";
    private static final String GATED = """
            [{"id":"send","type":"notify.mock","params":{"channel":"EMAIL","message":"hi"}},
             {"id":"after","type":"text.transform","params":{"operation":"TRIM","text":"x"},"dependsOn":["send"]}]""";

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ExecutionEngine engine;
    @Autowired TaskClaimer claimer;
    @Autowired TaskWorker worker;
    @Autowired DeadlineJob deadlines;
    @Autowired ObjectMapper mapper;

    private long start(String name, String tasksJson) throws Exception {
        long wf = workflows.create(ADMIN, name, null,
                mapper.readTree("{\"schemaVersion\":1,\"tasks\":" + tasksJson + "}")).id();
        workflows.publish(ADMIN, wf, null);
        return executions.start(ADMIN, wf, null).executionId();
    }

    private ExecutionDto load(long executionId) {
        return executions.get(ADMIN, executionId);
    }

    private String status(long executionId, String taskKey) {
        return load(executionId).tasks().stream().filter(t -> t.taskKey().equals(taskKey)).findFirst()
                .map(TaskDto::status).orElseThrow();
    }

    private List<String> actions(long executionId) {
        return executions.timeline(ADMIN, executionId).stream().map(TimelineEntry::action).toList();
    }

    private void passRunDeadline(long executionId) {
        jdbc.update("UPDATE workflow_executions SET deadline_at = now() - interval '1 second' WHERE id = ?", executionId);
    }

    private void passApprovalExpiry(long executionId) {
        jdbc.update("UPDATE approval_requests SET expires_at = now() - interval '1 second' WHERE execution_id = ?", executionId);
    }

    @Test
    void limitsComeFromConfigurationAndNothingHappensBeforeThem() throws Exception {
        long ex = start("limits", GATED);
        ExecutionDto run = load(ex);
        assertThat(run.deadlineAt()).isCloseTo(run.createdAt().plus(Duration.ofHours(2)), within(1, ChronoUnit.SECONDS));
        assertThat(run.approvals().get(0).expiresAt())
                .isCloseTo(run.approvals().get(0).createdAt().plus(Duration.ofMinutes(30)), within(1, ChronoUnit.SECONDS));

        assertThat(deadlines.enforce()).isEqualTo(new DeadlineJob.Result(0, 0));
        assertThat(load(ex).status()).isEqualTo("WAITING_FOR_APPROVAL");
    }

    @Test
    void runPastItsDeadlineTimesOutButTheRunningTaskStillRecordsItsResult() throws Exception {
        long ex = start("timeout", TWO_STEPS);
        ClaimedTask running = claimer.claimNext("w1", 60_000).orElseThrow();
        passRunDeadline(ex);

        assertThat(deadlines.enforce()).isEqualTo(new DeadlineJob.Result(0, 1));
        ExecutionDto timedOut = load(ex);
        assertThat(timedOut.status()).isEqualTo("TIMED_OUT");
        assertThat(timedOut.failureReason()).contains("deadline");
        assertThat(timedOut.completedAt()).isNotNull();
        assertThat(status(ex, "first")).isEqualTo("RUNNING");
        assertThat(status(ex, "second")).isEqualTo("CANCELLED");

        assertThat(engine.completeTask(running, new TaskOutcome.Success("{\"result\":\"a\"}"))).isTrue();
        assertThat(status(ex, "first")).isEqualTo("SUCCEEDED");
        assertThat(load(ex).status()).isEqualTo("TIMED_OUT");
        assertThat(worker.drain(5)).isZero();
        assertThat(deadlines.enforce()).isEqualTo(new DeadlineJob.Result(0, 0)); // applied once
        assertThat(actions(ex)).containsOnlyOnce("EXECUTION_TIMED_OUT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'EXECUTION_TIMED_OUT'",
                Long.class)).isEqualTo(1);
    }

    @Test
    void noTaskIsClaimedAfterTheDeadlineEvenBeforeTheJobRuns() throws Exception {
        long ex = start("noclaim", TWO_STEPS);
        passRunDeadline(ex);
        assertThat(worker.drain(5)).isZero();
        assertThat(status(ex, "first")).isEqualTo("READY");
    }

    @Test
    void operatorRetryGivesATimedOutRunAFreshDeadline() throws Exception {
        long ex = start("retry", TWO_STEPS);
        assertThat(worker.drain(1)).isEqualTo(1);
        passRunDeadline(ex);
        deadlines.enforce();

        executions.retry(ADMIN, ex);
        assertThat(load(ex).deadlineAt()).isAfter(Instant.now().plus(Duration.ofMinutes(110)));
        assertThat(load(ex).failureReason()).isNull();
        assertThat(worker.drain(5)).isEqualTo(1); // only "second"; "first" is kept
        assertThat(load(ex).status()).isEqualTo("COMPLETED");
    }

    @Test
    void runTimeoutCountsApprovalWaitsAndClosesTheOpenApproval() throws Exception {
        long ex = start("waiting", GATED);
        passRunDeadline(ex);
        assertThat(deadlines.enforce()).isEqualTo(new DeadlineJob.Result(0, 1));
        assertThat(load(ex).status()).isEqualTo("TIMED_OUT");
        assertThat(load(ex).approvals().get(0).status()).isEqualTo("CANCELLED");
    }

    @Test
    void unansweredApprovalExpiresFailsTheRunAndCanBeRetriedWithANewApproval() throws Exception {
        long ex = start("expire", GATED);
        passApprovalExpiry(ex);
        assertThat(deadlines.enforce()).isEqualTo(new DeadlineJob.Result(1, 0));

        ExecutionDto failed = load(ex);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.failureReason()).contains("send").contains("expired");
        assertThat(failed.approvals().get(0).status()).isEqualTo("EXPIRED");
        assertThat(failed.approvals().get(0).decidedBy()).isNull();
        TaskDto send = failed.tasks().get(0);
        assertThat(send.status()).isEqualTo("FAILED");
        assertThat(send.errorCategory()).isEqualTo("APPROVAL_EXPIRED");
        assertThat(send.attemptCount()).isZero(); // never ran
        assertThat(status(ex, "after")).isEqualTo("CANCELLED");
        assertThat(actions(ex)).containsSubsequence("APPROVAL_EXPIRED", "EXECUTION_FAILED");

        executions.retry(ADMIN, ex);
        ExecutionDto retried = load(ex);
        assertThat(retried.approvals()).extracting(a -> a.status()).containsExactly("EXPIRED", "PENDING");
        executions.decide(MEMBER, retried.approvals().get(1).id(), true, null);
        worker.drain(5);
        assertThat(load(ex).status()).isEqualTo("COMPLETED");
    }

    @Test
    void lateDecisionIsRefusedEvenBeforeTheJobRuns() throws Exception {
        long ex = start("late", GATED);
        long approvalId = load(ex).approvals().get(0).id();
        passApprovalExpiry(ex);
        assertThatThrownBy(() -> executions.decide(MEMBER, approvalId, true, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("expired");
        assertThat(status(ex, "send")).isEqualTo("WAITING_FOR_APPROVAL");

        deadlines.enforce();
        assertThatThrownBy(() -> executions.decide(MEMBER, approvalId, true, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("already EXPIRED");
    }

    @Test
    void severalNodesRunningTheJobApplyEachLimitOnce() throws Exception {
        long expiring = start("race-approval", GATED);
        long timingOut = start("race-run", TWO_STEPS);
        passApprovalExpiry(expiring);
        passRunDeadline(timingOut);

        int approvalsExpired = 0;
        int runsTimedOut = 0;
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            Callable<DeadlineJob.Result> node = () -> {
                go.await();
                return deadlines.enforce();
            };
            List<Future<DeadlineJob.Result>> results = List.of(pool.submit(node), pool.submit(node), pool.submit(node), pool.submit(node));
            go.countDown();
            for (Future<DeadlineJob.Result> result : results) {
                approvalsExpired += result.get().approvalsExpired();
                runsTimedOut += result.get().executionsTimedOut();
            }
        }
        assertThat(approvalsExpired).isEqualTo(1);
        assertThat(runsTimedOut).isEqualTo(1);
        assertThat(actions(expiring)).containsOnlyOnce("APPROVAL_EXPIRED");
        assertThat(actions(timingOut)).containsOnlyOnce("EXECUTION_TIMED_OUT");
    }
}
