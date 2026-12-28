package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionDtos.TimelineEntry;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.ClaimedTask;
import com.orchestrix.execution.engine.ExecutionEngine;
import com.orchestrix.execution.engine.LeaseRecoveryJob;
import com.orchestrix.execution.engine.TaskClaimer;
import com.orchestrix.execution.engine.TaskOutcome;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.workflow.WorkflowService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;

class ExecutionEngineIT extends IntegrationTestBase {

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ExecutionEngine engine;
    @Autowired TaskClaimer claimer;
    @Autowired TaskWorker worker;
    @Autowired LeaseRecoveryJob recovery;
    @Autowired ObjectMapper mapper;

    private long publish(String name, String tasksJson) throws Exception {
        JsonNode definition = mapper.readTree("{\"schemaVersion\":1,\"tasks\":" + tasksJson + "}");
        long id = workflows.create(ADMIN, name, null, definition).id();
        workflows.publish(ADMIN, id, null);
        return id;
    }

    private long run(long workflowId) {
        return executions.start(ADMIN, workflowId, null).executionId();
    }

    private ExecutionDto load(long executionId) {
        return executions.get(ADMIN, executionId);
    }

    private TaskDto task(ExecutionDto execution, String key) {
        return execution.tasks().stream().filter(t -> t.taskKey().equals(key)).findFirst().orElseThrow();
    }

    private List<String> actions(long executionId, String taskKey) {
        return executions.timeline(ADMIN, executionId).stream()
                .filter(e -> e.details() != null && taskKey.equals(e.details().path("taskKey").asText()))
                .map(TimelineEntry::action).toList();
    }

    @Test
    void diamondRunsInDependencyOrderAndPassesData() throws Exception {
        long wf = publish("diamond", """
                [{"id":"fetch","type":"http.mock","params":{"endpoint":"weather","city":"Delhi"}},
                 {"id":"upper","type":"text.transform","params":{"operation":"UPPERCASE","inputFrom":"fetch"},"dependsOn":["fetch"]},
                 {"id":"count","type":"text.transform","params":{"operation":"WORD_COUNT","inputFrom":"fetch"},"dependsOn":["fetch"]},
                 {"id":"join","type":"math.arithmetic","params":{"operation":"ADD","operands":[1],"inputFrom":"count"},"dependsOn":["upper","count"]}]""");
        long ex = run(wf);
        ExecutionDto started = load(ex);
        assertThat(task(started, "fetch").status()).isEqualTo("READY");
        assertThat(task(started, "join").status()).isEqualTo("BLOCKED");

        assertThat(worker.drain(10)).isEqualTo(4);
        ExecutionDto done = load(ex);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(task(done, "upper").output().path("result").asText()).startsWith("DELHI:");
        assertThat(task(done, "join").output().path("result").asText()).isEqualTo("4"); // 3 words + 1

        // The join task started only after both prerequisites succeeded.
        List<TimelineEntry> timeline = executions.timeline(ADMIN, ex);
        int joinStarted = indexOf(timeline, "TASK_STARTED", "join");
        assertThat(joinStarted).isGreaterThan(indexOf(timeline, "TASK_SUCCEEDED", "upper"));
        assertThat(joinStarted).isGreaterThan(indexOf(timeline, "TASK_SUCCEEDED", "count"));
        // Every state change also produced an outbox event in the same transaction.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE payload->>'executionId' = ?",
                Long.class, String.valueOf(ex))).isGreaterThanOrEqualTo(timeline.size());
    }

    @Test
    @Timeout(60)
    void aHugeNumberFromAnEarlierTaskFailsAtOnceAndLaterRunsStillWork() throws Exception {
        long attack = run(publish("huge number", """
                [{"id":"text","type":"text.transform","params":{"operation":"UPPERCASE","text":"1e40000000"}},
                 {"id":"sum","type":"math.arithmetic","params":{"operation":"ADD","operands":[1],"inputFrom":"text"},"dependsOn":["text"],"maxAttempts":3}]"""));
        assertThat(worker.drain(10)).isEqualTo(2);

        ExecutionDto failed = load(attack);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(task(failed, "text").output().path("result").asText()).isEqualTo("1E40000000");
        assertThat(task(failed, "sum").status()).isEqualTo("FAILED");
        assertThat(task(failed, "sum").errorCategory()).isEqualTo("INVALID_INPUT");
        assertThat(task(failed, "sum").attemptCount()).isEqualTo(1); // permanent, so not retried

        long normal = run(publish("normal number", """
                [{"id":"text","type":"text.transform","params":{"operation":"TRIM","text":" 12.5 "}},
                 {"id":"sum","type":"math.arithmetic","params":{"operation":"ADD","operands":[1],"inputFrom":"text"},"dependsOn":["text"]}]"""));
        worker.drain(10);
        assertThat(load(normal).status()).isEqualTo("COMPLETED");
        assertThat(task(load(normal), "sum").output().path("result").asText()).isEqualTo("13.5");
    }

    private static int indexOf(List<TimelineEntry> timeline, String action, String key) {
        for (int i = 0; i < timeline.size(); i++) {
            TimelineEntry e = timeline.get(i);
            if (e.action().equals(action) && e.details() != null && key.equals(e.details().path("taskKey").asText())) {
                return i;
            }
        }
        throw new AssertionError(action + " for " + key + " not found");
    }

    @Test
    void retryableFailureIsRetriedUntilSuccess() throws Exception {
        long ex = run(publish("flaky", "[{\"id\":\"f\",\"type\":\"http.mock\",\"params\":{\"endpoint\":\"flaky\"},\"maxAttempts\":3}]"));
        worker.drain(10);
        ExecutionDto done = load(ex);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(task(done, "f").attemptCount()).isEqualTo(3);
        assertThat(actions(ex, "f")).containsSubsequence("TASK_RETRY_SCHEDULED", "TASK_RETRY_SCHEDULED", "TASK_SUCCEEDED");
    }

    @Test
    void retriesNeverExceedMaxAttemptsAndFailureCancelsDependents() throws Exception {
        long ex = run(publish("down", """
                [{"id":"call","type":"http.mock","params":{"endpoint":"unavailable"},"maxAttempts":2},
                 {"id":"after","type":"text.transform","params":{"operation":"TRIM","text":"x"},"dependsOn":["call"]}]"""));
        worker.drain(10);
        ExecutionDto done = load(ex);
        assertThat(done.status()).isEqualTo("FAILED");
        assertThat(done.failureReason()).contains("call");
        assertThat(task(done, "call").status()).isEqualTo("FAILED");
        assertThat(task(done, "call").attemptCount()).isEqualTo(2);
        assertThat(task(done, "after").status()).isEqualTo("CANCELLED");
        assertThat(task(done, "after").attemptCount()).isZero(); // never ran
    }

    @Test
    void permanentFailureIsNotRetried() throws Exception {
        long ex = run(publish("div0", "[{\"id\":\"d\",\"type\":\"math.arithmetic\",\"params\":{\"operation\":\"DIVIDE\",\"operands\":[1,0]}}]"));
        worker.drain(10);
        TaskDto d = task(load(ex), "d");
        assertThat(d.status()).isEqualTo("FAILED");
        assertThat(d.attemptCount()).isEqualTo(1);
        assertThat(d.errorCategory()).isEqualTo("INVALID_INPUT");
    }

    @Test
    void concurrentWorkersNeverClaimTheSameTask() throws Exception {
        StringBuilder tasks = new StringBuilder("[");
        for (int i = 0; i < 20; i++) {
            tasks.append(i == 0 ? "" : ",").append("{\"id\":\"t").append(i)
                    .append("\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}");
        }
        long ex = run(publish("wide", tasks.append("]").toString()));

        List<Long> claimed = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        for (int w = 0; w < 6; w++) {
            String workerId = "test-worker-" + w;
            pool.submit(() -> {
                start.await();
                Optional<ClaimedTask> next;
                while ((next = claimer.claimNext(workerId, 60_000)).isPresent()) {
                    claimed.add(next.get().taskId());
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(claimed).hasSize(20).doesNotHaveDuplicates();
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT lease_owner) FROM task_executions WHERE execution_id = ?",
                Integer.class, ex)).isGreaterThan(1);
        assertThat(load(ex).tasks()).allMatch(t -> t.status().equals("RUNNING") && t.attemptCount() == 1);
    }

    @Test
    void expiredLeaseIsRecoveredAndTheSlowWorkersLateResultIsDiscarded() throws Exception {
        long ex = run(publish("lease", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"UPPERCASE\",\"text\":\"hi\"}}]"));
        ClaimedTask crashed = claimer.claimNext("worker-that-crashed", 60_000).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second' WHERE id = ?", crashed.taskId());

        assertThat(recovery.recoverExpired()).isEqualTo(1);
        TaskDto afterRecovery = task(load(ex), "a");
        assertThat(afterRecovery.status()).isEqualTo("RETRY_WAIT");
        assertThat(afterRecovery.leaseOwner()).isNull();

        // The "crashed" worker wakes up and reports: its lease is gone, so the result is ignored.
        assertThat(engine.completeTask(crashed, new TaskOutcome.Success("{\"result\":\"late\"}"))).isFalse();
        assertThat(actions(ex, "a")).contains("TASK_LEASE_EXPIRED", "STALE_RESULT_DISCARDED");

        assertThat(worker.drain(5)).isEqualTo(1);
        TaskDto done = task(load(ex), "a");
        assertThat(done.status()).isEqualTo("SUCCEEDED");
        assertThat(done.attemptCount()).isEqualTo(2);
        assertThat(done.output().path("result").asText()).isEqualTo("HI");
    }

    static List<TaskOutcome> everyOutcomeAWorkerCanReport() {
        return List.of(
                new TaskOutcome.Success("{\"result\":\"from the old attempt\"}"),
                new TaskOutcome.Failure(true, "OLD_ATTEMPT", "retryable"),
                new TaskOutcome.Failure(false, "OLD_ATTEMPT", "final"));
    }

    /**
     * Both attempts have the same lease owner on purpose, so only the attempt number tells them
     * apart. WorkerPool never does this: a slot starts nothing new until its old attempt has ended.
     */
    @ParameterizedTest
    @MethodSource("everyOutcomeAWorkerCanReport")
    void anOldAttemptCannotReportOverANewerOneWithTheSameLeaseOwner(TaskOutcome late) throws Exception {
        long ex = runWithADependentTask();
        ClaimedTask older = claimer.claimNext("same-owner", 60_000).orElseThrow();
        ClaimedTask newer = loseTheLeaseAndClaimAgain(older);

        List<Map<String, Object>> before = storedState(ex);
        assertThat(engine.completeTask(older, late)).isFalse();
        assertThat(storedState(ex)).isEqualTo(before);
        assertThat(actions(ex, "a")).containsOnlyOnce("STALE_RESULT_DISCARDED");

        assertThat(engine.completeTask(newer, new TaskOutcome.Success("{\"result\":\"from the new attempt\"}"))).isTrue();
        assertThat(task(load(ex), "a").output().path("result").asText()).isEqualTo("from the new attempt");
        assertThat(task(load(ex), "b").status()).isEqualTo("READY");
    }

    @Test
    void anOldAttemptCannotRenewTheLeaseOfANewerOneWithTheSameLeaseOwner() throws Exception {
        long ex = runWithADependentTask();
        ClaimedTask older = claimer.claimNext("same-owner", 60_000).orElseThrow();
        ClaimedTask newer = loseTheLeaseAndClaimAgain(older);

        List<Map<String, Object>> before = storedState(ex);
        assertThat(claimer.renewLease(older, 600_000)).isFalse();
        assertThat(storedState(ex)).isEqualTo(before);
        assertThat(claimer.renewLease(newer, 600_000)).isTrue();
    }

    private long runWithADependentTask() throws Exception {
        return run(publish("two attempts", """
                [{"id":"a","type":"text.transform","params":{"operation":"TRIM","text":"x"},"maxAttempts":3},
                 {"id":"b","type":"text.transform","params":{"operation":"TRIM","inputFrom":"a"},"dependsOn":["a"]}]"""));
    }

    private ClaimedTask loseTheLeaseAndClaimAgain(ClaimedTask older) {
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second' WHERE id = ?", older.taskId());
        assertThat(recovery.recoverExpired()).isEqualTo(1);
        ClaimedTask newer = claimer.claimNext(older.workerId(), 60_000).orElseThrow();
        assertThat(newer.taskId()).isEqualTo(older.taskId());
        assertThat(newer.workerId()).isEqualTo(older.workerId());
        assertThat(List.of(older.attempt(), newer.attempt())).containsExactly(1, 2);
        return newer;
    }

    /** Every column of the run and its tasks, so any write by the old attempt shows up. */
    private List<Map<String, Object>> storedState(long executionId) {
        List<Map<String, Object>> rows = new ArrayList<>(
                jdbc.queryForList("SELECT * FROM workflow_executions WHERE id = ?", executionId));
        rows.addAll(jdbc.queryForList("SELECT * FROM task_executions WHERE execution_id = ? ORDER BY id", executionId));
        return rows;
    }

    @Test
    void expiredLeaseWithNoAttemptsLeftTimesOutTheTask() throws Exception {
        long ex = run(publish("lease1", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"},\"maxAttempts\":1}]"));
        ClaimedTask claim = claimer.claimNext("w", 60_000).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second' WHERE id = ?", claim.taskId());
        recovery.recoverExpired();
        ExecutionDto done = load(ex);
        assertThat(task(done, "a").status()).isEqualTo("TIMED_OUT");
        assertThat(done.status()).isEqualTo("FAILED");
    }

    @Test
    void approvalGatedTaskCannotRunBeforeApproval() throws Exception {
        long ex = run(publish("approve", """
                [{"id":"msg","type":"text.transform","params":{"operation":"UPPERCASE","text":"deploy done"}},
                 {"id":"send","type":"notify.mock","params":{"channel":"SLACK","inputFrom":"msg"},"dependsOn":["msg"]}]"""));
        worker.drain(10);
        ExecutionDto waiting = load(ex);
        assertThat(waiting.status()).isEqualTo("WAITING_FOR_APPROVAL");
        assertThat(task(waiting, "send").status()).isEqualTo("WAITING_FOR_APPROVAL");
        assertThat(worker.drain(10)).isZero(); // nothing claimable while waiting

        long approvalId = waiting.approvals().get(0).id();
        assertThatThrownBy(() -> executions.decide(OUTSIDER, approvalId, true, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("not found");
        executions.decide(MEMBER, approvalId, true, "looks right");
        assertThat(worker.drain(10)).isEqualTo(1);
        ExecutionDto done = load(ex);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(task(done, "send").output().path("preview").asText()).isEqualTo("DEPLOY DONE");
        assertThatThrownBy(() -> executions.decide(MEMBER, approvalId, true, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("already APPROVED");
    }

    @Test
    void nobodyCanApproveARunTheyStartedNotEvenAnAdmin() throws Exception {
        long wf = publish("self-approval", "[{\"id\":\"send\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"EMAIL\",\"message\":\"x\"}}]");
        long ex = run(wf); // started by ADMIN
        long approvalId = load(ex).approvals().get(0).id();

        assertThatThrownBy(() -> executions.decide(ADMIN, approvalId, true, "fine by me"))
                .isInstanceOf(ApiException.class).hasMessageContaining("another member");
        assertThat(load(ex).approvals().get(0).status()).isEqualTo("PENDING");
        assertThat(worker.drain(5)).isZero();

        executions.decide(MEMBER, approvalId, true, null);
        assertThat(worker.drain(5)).isEqualTo(1);

        // Saying no to your own request only stops work, so it is allowed.
        long second = run(wf);
        executions.decide(ADMIN, load(second).approvals().get(0).id(), false, "changed my mind");
        assertThat(load(second).status()).isEqualTo("FAILED");
    }

    @Test
    void aToolThatIsUnsafeToRepeatIsNotRunAgainAfterItsWorkerDied() throws Exception {
        long ex = run(publish("unsafe", "[{\"id\":\"send\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"EMAIL\",\"message\":\"x\"}}]"));
        executions.decide(MEMBER, load(ex).approvals().get(0).id(), true, null);
        ClaimedTask crashed = claimer.claimNext("worker-that-crashed", 60_000).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second' WHERE id = ?", crashed.taskId());

        recovery.recoverExpired();

        assertThat(worker.drain(5)).isZero();
        TaskDto send = task(load(ex), "send");
        assertThat(send.status()).isEqualTo("FAILED");
        assertThat(send.errorCategory()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(send.attemptCount()).isEqualTo(1);
        assertThat(load(ex).status()).isEqualTo("FAILED");

        // An operator who has checked can still repeat it, and that needs a fresh approval.
        executions.retry(ADMIN, ex);
        assertThat(load(ex).status()).isEqualTo("WAITING_FOR_APPROVAL");
    }

    @Test
    void rejectedApprovalFailsTheExecution() throws Exception {
        long ex = run(publish("reject", "[{\"id\":\"send\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"EMAIL\",\"message\":\"hi\"}}]"));
        executions.decide(MEMBER, load(ex).approvals().get(0).id(), false, "not now");
        ExecutionDto done = load(ex);
        assertThat(done.status()).isEqualTo("FAILED");
        assertThat(task(done, "send").errorCategory()).isEqualTo("APPROVAL_REJECTED");
        assertThat(task(done, "send").attemptCount()).isZero();
    }

    @Test
    void oneOtherPersonCannotOverruleARejectionAlone() throws Exception {
        WorkspaceContext operator = new WorkspaceContext(1L, 3L, WorkspaceRole.OPERATOR);
        WorkspaceContext memberAsOperator = new WorkspaceContext(1L, 2L, WorkspaceRole.OPERATOR);
        long wf = publish("overrule", "[{\"id\":\"send\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"EMAIL\",\"message\":\"hi\"}}]");
        long ex = run(wf);
        executions.decide(MEMBER, load(ex).approvals().get(0).id(), false, "not now");
        executions.retry(operator, ex);
        long secondApproval = load(ex).approvals().get(1).id();

        assertThatThrownBy(() -> executions.decide(operator, secondApproval, true, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("after it was rejected");
        executions.decide(MEMBER, secondApproval, true, "fine now");

        // Whoever rejected a run may change their own mind.
        long another = run(wf);
        executions.decide(MEMBER, load(another).approvals().get(0).id(), false, null);
        executions.retry(memberAsOperator, another);
        executions.decide(memberAsOperator, load(another).approvals().get(1).id(), true, null);
        assertThat(worker.drain(5)).isEqualTo(2);
    }

    @Test
    void theAuditTrailHoldsWhatEachToolDeclaresAndNothingElse() throws Exception {
        long ex = run(publish("audit", "[{\"id\":\"send\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"SLACK\",\"message\":\"private text\"}}]"));
        executions.decide(MEMBER, load(ex).approvals().get(0).id(), true, null);
        worker.drain(5);

        String select = "SELECT metadata::text FROM audit_events WHERE execution_id = ? AND action = ?";
        JsonNode started = mapper.readTree(jdbc.queryForObject(select, String.class, ex, "TASK_STARTED"));
        assertThat(started.path("tool").asText()).isEqualTo("notify.mock");
        assertThat(started.path("toolVersion").asInt()).isEqualTo(1);
        assertThat(started.path("param.channel").asText()).isEqualTo("SLACK");
        assertThat(mapper.readTree(jdbc.queryForObject(select, String.class, ex, "TASK_SUCCEEDED"))
                .path("output.idempotencyKey").asText()).isEqualTo(ex + ":send");
        assertThat(jdbc.queryForObject("SELECT string_agg(metadata::text, ' ') FROM audit_events", String.class))
                .doesNotContain("private text");
        assertThat(jdbc.queryForObject("SELECT string_agg(payload::text, ' ') FROM outbox_events", String.class))
                .doesNotContain("param.channel");
    }

    @Test
    void cancelStopsSchedulingButLetsTheRunningTaskFinish() throws Exception {
        long ex = run(publish("cancel", """
                [{"id":"first","type":"text.transform","params":{"operation":"TRIM","text":" a "}},
                 {"id":"second","type":"text.transform","params":{"operation":"TRIM","inputFrom":"first"},"dependsOn":["first"]}]"""));
        ClaimedTask running = claimer.claimNext("w1", 60_000).orElseThrow();
        executions.cancel(ADMIN, ex);

        ExecutionDto cancelled = load(ex);
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
        assertThat(task(cancelled, "first").status()).isEqualTo("RUNNING");
        assertThat(task(cancelled, "second").status()).isEqualTo("CANCELLED");

        assertThat(engine.completeTask(running, new TaskOutcome.Success("{\"result\":\"a\"}"))).isTrue();
        ExecutionDto after = load(ex);
        assertThat(after.status()).isEqualTo("CANCELLED");
        assertThat(task(after, "first").status()).isEqualTo("SUCCEEDED");
        assertThat(task(after, "second").status()).isEqualTo("CANCELLED");
        assertThat(worker.drain(5)).isZero();
    }

    @Test
    void onlyRequesterOrOperatorCanCancel() throws Exception {
        long ex = run(publish("perm", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}]"));
        assertThatThrownBy(() -> executions.cancel(MEMBER, ex)).isInstanceOf(ApiException.class)
                .hasMessageContaining("requester or an operator");
        assertThatThrownBy(() -> executions.cancel(OUTSIDER, ex)).hasMessageContaining("not found");
    }

    @Test
    void operatorRetryRerunsOnlyFailedWorkAndKeepsSucceededTasks() throws Exception {
        long ex = run(publish("retry", """
                [{"id":"ok","type":"text.transform","params":{"operation":"TRIM","text":"x"}},
                 {"id":"bad","type":"http.mock","params":{"endpoint":"flaky"},"maxAttempts":1,"dependsOn":["ok"]}]"""));
        worker.drain(10);
        assertThat(load(ex).status()).isEqualTo("FAILED");

        executions.retry(ADMIN, ex);
        ExecutionDto retried = load(ex);
        assertThat(retried.status()).isEqualTo("RUNNING");
        assertThat(task(retried, "ok").status()).isEqualTo("SUCCEEDED");
        assertThat(task(retried, "ok").attemptCount()).isEqualTo(1);
        assertThat(task(retried, "bad").status()).isEqualTo("READY");
        assertThat(task(retried, "bad").attemptCount()).isZero();
    }

    @Test
    void executionKeepsItsVersionWhenANewVersionIsPublished() throws Exception {
        long wf = publish("versions", "[{\"id\":\"v1task\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}]");
        long ex = run(wf);
        workflows.addVersion(ADMIN, wf, mapper.readTree(
                "{\"schemaVersion\":1,\"tasks\":[{\"id\":\"v2task\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"y\"}}]}"));
        workflows.publish(ADMIN, wf, 2);
        worker.drain(10);

        ExecutionDto first = load(ex);
        assertThat(first.versionNumber()).isEqualTo(1);
        assertThat(first.tasks()).extracting(TaskDto::taskKey).containsExactly("v1task");
        assertThat(load(run(wf)).versionNumber()).isEqualTo(2);
        assertThat(workflows.get(ADMIN, wf).versions()).extracting(v -> v.status()).containsExactly("PUBLISHED", "ARCHIVED");
    }

    @Test
    void idempotencyKeyReturnsTheOriginalExecution() throws Exception {
        long wf = publish("idem", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}]");
        var first = executions.start(ADMIN, wf, "order-42");
        var second = executions.start(ADMIN, wf, "order-42");
        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.executionId()).isEqualTo(first.executionId());

        long other = publish("other", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}]");
        assertThatThrownBy(() -> executions.start(ADMIN, other, "order-42"))
                .isInstanceOf(ApiException.class).hasMessageContaining("another workflow");
    }

    @Test
    void requesterLosingMembershipStopsTheirTasksFromRunning() throws Exception {
        long wf = publish("revoke", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}]");
        long ex = executions.start(MEMBER, wf, null).executionId();
        jdbc.update("DELETE FROM workspace_members WHERE workspace_id = 1 AND user_id = 2");
        worker.drain(5);
        TaskDto a = task(load(ex), "a");
        assertThat(a.status()).isEqualTo("FAILED");
        assertThat(a.errorCategory()).isEqualTo("NOT_AUTHORIZED");
    }

    @Test
    void workflowsAreInvisibleAcrossWorkspaces() throws Exception {
        long wf = publish("private", "[{\"id\":\"a\",\"type\":\"text.transform\",\"params\":{\"operation\":\"TRIM\",\"text\":\"x\"}}]");
        long ex = run(wf);
        assertThatThrownBy(() -> workflows.get(OUTSIDER, wf)).hasMessageContaining("not found");
        assertThatThrownBy(() -> executions.start(OUTSIDER, wf, null)).hasMessageContaining("not found");
        assertThatThrownBy(() -> executions.get(OUTSIDER, ex)).hasMessageContaining("not found");
        assertThatThrownBy(() -> executions.timeline(OUTSIDER, ex)).hasMessageContaining("not found");
        assertThat(workflows.list(OUTSIDER, Pageable.unpaged())).isEmpty();
        assertThat(executions.timeline(ADMIN, ex).stream().map(TimelineEntry::action).collect(Collectors.toList()))
                .startsWith("EXECUTION_STARTED");
    }
}
