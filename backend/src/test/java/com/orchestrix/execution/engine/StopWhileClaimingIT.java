package com.orchestrix.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.it.IntegrationTestBase;
import com.orchestrix.workflow.WorkflowService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stopping a run (cancel, permanent failure, rejection, time limits, lease recovery) while workers claim its tasks.
 *
 * The order of events is forced, not hoped for: a test keeps one transaction open at a known point, waits until
 * PostgreSQL itself reports that the other one is blocked by it, and only then lets it commit. The last two tests
 * use the real worker pool without any forced order.
 */
@Timeout(120)
class StopWhileClaimingIT extends IntegrationTestBase {

    private static final long LEASE_MS = 60_000;

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ExecutionEngine engine;
    @Autowired TaskClaimer claimer;
    @Autowired TaskWorker worker;
    @Autowired WorkerPool pool;
    @Autowired LeaseRecoveryJob recovery;
    @Autowired DeadlineJob deadlines;
    @Autowired ObjectMapper mapper;
    @Autowired PlatformTransactionManager transactions;

    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final List<Held<?>> held = new ArrayList<>();

    /** A transaction that has done its work but is not committed until {@link #commit}. */
    private record Held<T>(T value, int pid, CountDownLatch release, Future<?> end) {
        void commit() throws Exception {
            release.countDown();
            end.get(30, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void everyRunAndTaskIsInAConsistentState() {
        held.forEach(h -> h.release().countDown());
        threads.shutdown();
        assertCount("open tasks or approvals in a finished run", """
                SELECT count(*) FROM workflow_executions e WHERE e.status IN ('COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                AND (EXISTS (SELECT 1 FROM task_executions t WHERE t.execution_id = e.id
                             AND t.status IN ('BLOCKED', 'READY', 'RETRY_WAIT', 'WAITING_FOR_APPROVAL'))
                     OR EXISTS (SELECT 1 FROM approval_requests a WHERE a.execution_id = e.id AND a.status = 'PENDING'))""");
        assertCount("completed runs with an unfinished task", """
                SELECT count(*) FROM task_executions t JOIN workflow_executions e ON e.id = t.execution_id
                WHERE e.status = 'COMPLETED' AND t.status <> 'SUCCEEDED'""");
        assertCount("attempts that started twice", """
                SELECT count(*) FROM (SELECT 1 FROM audit_events WHERE action = 'TASK_STARTED'
                GROUP BY resource_id, metadata ->> 'attempt' HAVING count(*) > 1) x""");
        assertCount("cancelled tasks that had started an attempt and never ended it", """
                SELECT count(*) FROM task_executions t WHERE t.status = 'CANCELLED' AND t.attempt_count <>
                (SELECT count(*) FROM audit_events a WHERE a.resource_type = 'TASK' AND a.resource_id = t.id
                 AND a.action IN ('TASK_RETRY_SCHEDULED', 'TASK_LEASE_EXPIRED'))""");
        assertCount("runs stopped more than once", """
                SELECT count(*) FROM (SELECT 1 FROM audit_events WHERE action IN ('EXECUTION_CANCELLED', 'EXECUTION_FAILED',
                'EXECUTION_TIMED_OUT', 'EXECUTION_COMPLETED') GROUP BY execution_id HAVING count(*) > 1) x""");
        assertCount("audit rows without their outbox row", """
                SELECT abs((SELECT count(*) FROM audit_events WHERE execution_id IS NOT NULL AND action <> 'STALE_RESULT_DISCARDED')
                - (SELECT count(*) FROM outbox_events))""");
    }

    // --- the defect: every try of the stop met another claim ------------------------------------

    enum Stop { CANCEL, PERMANENT_FAILURE, REJECTION, APPROVAL_EXPIRY, RUN_TIMEOUT, LEASE_RECOVERY }

    /**
     * Three claims are in progress and commit one after the other, each at the moment the stop waits for it.
     * Before the fix, each commit cost the stop one of its three tries, so every case here failed every time.
     */
    @ParameterizedTest
    @EnumSource(Stop.class)
    void aRunCanBeStoppedWhileWorkersKeepClaimingItsTasks(Stop stop) throws Exception {
        long run = start(ADMIN, "stop", gate("gate"), alwaysDown("down"), text("t1"), text("t2"), text("t3"), text("t4"), text("t5"));
        long approval = load(run).approvals().get(0).id();
        ClaimedTask down = null;
        if (stop == Stop.PERMANENT_FAILURE) {
            down = claimer.claimById(taskId(run, "down"), "w-down", LEASE_MS).orElseThrow();
        } else if (stop == Stop.LEASE_RECOVERY) {
            executions.decide(MEMBER, approval, true, null);
            claimer.claimById(taskId(run, "gate"), "w-dead", LEASE_MS).orElseThrow();
            expireLease(taskId(run, "gate"));
        }
        List<Long> ready = jdbc.queryForList("SELECT id FROM task_executions WHERE execution_id = ? AND status = 'READY' ORDER BY id",
                Long.class, run);
        List<Held<ClaimedTask>> claims = List.of(
                hold(() -> claimer.claimNext("w1", LEASE_MS).orElseThrow()),
                hold(() -> claimer.claimNext("w2", LEASE_MS).orElseThrow()),
                hold(() -> claimer.claimForEvent("test", 1, "TASK_READY", ready.get(2), "w3", LEASE_MS).orElseThrow()));
        assertThat(claims).extracting(c -> c.value().taskId()).isEqualTo(ready.subList(0, 3));
        if (stop == Stop.APPROVAL_EXPIRY) {
            jdbc.update("UPDATE approval_requests SET expires_at = now() - interval '1 second' WHERE id = ?", approval);
        } else if (stop == Stop.RUN_TIMEOUT) {
            jdbc.update("UPDATE workflow_executions SET deadline_at = now() - interval '1 second' WHERE id = ?", run);
        }

        ClaimedTask failing = down;
        Future<?> stopping = threads.submit(() -> {
            switch (stop) {
                case CANCEL -> executions.cancel(ADMIN, run);
                case PERMANENT_FAILURE -> worker.runClaimed(failing);
                case REJECTION -> executions.decide(MEMBER, approval, false, "no");
                case APPROVAL_EXPIRY, RUN_TIMEOUT -> deadlines.enforce();
                case LEASE_RECOVERY -> recovery.recoverExpired();
            }
        });
        for (Held<ClaimedTask> claim : claims) {
            awaitSomeoneBlockedBy(claim);
            claim.commit();
        }
        stopping.get(30, TimeUnit.SECONDS);

        ExecutionDto stopped = load(run);
        assertThat(stopped.status()).isEqualTo(switch (stop) {
            case CANCEL -> "CANCELLED";
            case RUN_TIMEOUT -> "TIMED_OUT";
            default -> "FAILED";
        });
        Set<Long> claimed = claims.stream().map(c -> c.value().taskId()).collect(Collectors.toSet());
        String cause = switch (stop) {
            case PERMANENT_FAILURE -> "down";
            case REJECTION, APPROVAL_EXPIRY, LEASE_RECOVERY -> "gate";
            default -> "";
        };
        assertThat(stopped.tasks()).allSatisfy(t -> assertThat(t.status()).as(t.taskKey()).isEqualTo(
                claimed.contains(t.id()) ? "RUNNING" : t.taskKey().equals(cause) ? "FAILED" : "CANCELLED"));
        if (stop == Stop.PERMANENT_FAILURE) {
            assertThat(task(stopped, "down").errorCategory()).isEqualTo("PROVIDER_UNAVAILABLE");
        } else if (stop == Stop.CANCEL) {
            assertThat(jdbc.queryForObject("SELECT metadata ->> 'runningTasksLeftToFinish' FROM audit_events"
                    + " WHERE action = 'EXECUTION_CANCELLED'", String.class)).isEqualTo("3");
        }

        // Tasks that had started keep their real result, once, and start nothing new.
        claims.forEach(c -> worker.runClaimed(c.value()));
        assertThat(worker.drain(10)).isZero();
        ExecutionDto after = load(run);
        assertThat(after.status()).isEqualTo(stopped.status());
        assertThat(after.tasks()).filteredOn(t -> claimed.contains(t.id()))
                .allSatisfy(t -> assertThat(t.status()).isIn("SUCCEEDED", "FAILED"))
                .allSatisfy(t -> assertThat(t.attemptCount()).isEqualTo(1));
    }

    // --- one claim and one cancel, in every order -----------------------------------------------

    @Test
    void aTaskWhoseClaimRollsBackIsCancelledAndNotForgotten() throws Exception {
        long run = start(ADMIN, "rollback", text("a"), text("b"));
        Held<ClaimedTask> claim = hold(() -> claimer.claimNext("w1", LEASE_MS).orElseThrow(), true);
        Future<?> cancel = threads.submit(() -> executions.cancel(ADMIN, run));
        awaitSomeoneBlockedBy(claim);
        claim.commit(); // ends the transaction, which rolls back
        cancel.get(30, TimeUnit.SECONDS);

        assertThat(load(run).status()).isEqualTo("CANCELLED");
        assertThat(load(run).tasks()).allSatisfy(t -> {
            assertThat(t.status()).isEqualTo("CANCELLED");
            assertThat(t.attemptCount()).isZero();
        });
    }

    /**
     * The claim has the task's row and still has to write its audit row, which needs a share lock on the run. The
     * cancel has the run and waits for the task. This would be a deadlock if the run were locked with FOR UPDATE.
     */
    @Test
    void aClaimCanFinishWhileTheCancelWaitsForIt() throws Exception {
        long run = start(ADMIN, "no deadlock", text("a"), text("b"));
        long task = taskId(run, "a");
        long deadlocks = deadlocks();
        CountDownLatch cancelWaits = new CountDownLatch(1);
        CountDownLatch rowLocked = new CountDownLatch(1);
        int[] pid = new int[1];
        Future<ClaimedTask> claim = threads.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
            pid[0] = jdbc.queryForObject("SELECT pg_backend_pid() FROM task_executions WHERE id = ? FOR UPDATE", Integer.class, task);
            rowLocked.countDown();
            awaitLatch(cancelWaits);
            return claimer.claimById(task, "w1", LEASE_MS).orElseThrow();
        }));
        awaitLatch(rowLocked);
        Future<?> cancel = threads.submit(() -> executions.cancel(ADMIN, run));
        try {
            await("the cancel to wait for the claim", () -> blockedBy(pid[0]) > 0);
        } finally {
            cancelWaits.countDown();
        }
        ClaimedTask claimed = claim.get(30, TimeUnit.SECONDS);
        cancel.get(30, TimeUnit.SECONDS);

        assertThat(statuses(run)).isEqualTo(Map.of("a", "RUNNING", "b", "CANCELLED"));
        worker.runClaimed(claimed);
        assertThat(statuses(run)).isEqualTo(Map.of("a", "SUCCEEDED", "b", "CANCELLED"));
        assertThat(deadlocks()).isEqualTo(deadlocks);
    }

    /** The cancel came first and is not committed yet. It must hold back its own run and nothing else. */
    @Test
    void anOpenCancelKeepsItsOwnTasksAndBlocksNobodyElse() throws Exception {
        long run = start(ADMIN, "mine", text("a"), text("b"), text("c"));
        ClaimedTask running = claimer.claimNext("w1", LEASE_MS).orElseThrow();
        long sameWorkspace = start(ADMIN, "same workspace", text("x"));
        long otherWorkspace = start(OUTSIDER, "other workspace", text("y"));

        Held<Boolean> cancel = hold(() -> {
            engine.cancel(ADMIN, run);
            return true;
        });
        // Each of these runs while the cancel is open, so it would time out if it had to wait for it.
        assertThat(inTime(() -> claimer.claimNext("w2", LEASE_MS)).orElseThrow().executionId()).isEqualTo(sameWorkspace);
        assertThat(inTime(() -> claimer.claimNext("w3", LEASE_MS)).orElseThrow().executionId()).isEqualTo(otherWorkspace);
        assertThat(inTime(() -> claimer.claimNext("w4", LEASE_MS))).as("no task of the run being cancelled").isEmpty();
        assertThat(inTime(() -> claimer.renewLease(running, LEASE_MS))).as("the running task keeps its lease").isTrue();
        assertThatThrownBy(() -> inTime(() -> {
            executions.cancel(OUTSIDER, run);
            return true;
        })).hasRootCauseInstanceOf(ApiException.class).hasMessageContaining("not found");
        inTime(() -> {
            executions.cancel(OUTSIDER, otherWorkspace);
            return true;
        });
        cancel.commit();

        assertThat(statuses(run)).isEqualTo(Map.of("a", "RUNNING", "b", "CANCELLED", "c", "CANCELLED"));
        assertThat(load(run).status()).isEqualTo("CANCELLED");
        assertThat(load(sameWorkspace).status()).isEqualTo("RUNNING");
        assertThat(executions.get(OUTSIDER, otherWorkspace).status()).isEqualTo("CANCELLED");
    }

    @Test
    void anotherWorkspaceCannotCancelARunWhileItIsBeingClaimed() throws Exception {
        long run = start(ADMIN, "mine", text("a"), text("b"));
        Held<ClaimedTask> claim = hold(() -> claimer.claimNext("w1", LEASE_MS).orElseThrow());
        assertThatThrownBy(() -> inTime(() -> {
            executions.cancel(OUTSIDER, run);
            return true;
        })).hasRootCauseInstanceOf(ApiException.class).hasMessageContaining("not found");
        claim.commit();
        assertThat(load(run).status()).isEqualTo("RUNNING");
        assertThat(statuses(run)).isEqualTo(Map.of("a", "RUNNING", "b", "READY"));
    }

    @Test
    void twoCancelsAtOnceDuringClaimsBothSucceedAndCancelOnce() throws Exception {
        long run = start(ADMIN, "twice", text("a"), text("b"), text("c"), text("d"));
        List<Held<ClaimedTask>> claims = List.of(hold(() -> claimer.claimNext("w1", LEASE_MS).orElseThrow()),
                hold(() -> claimer.claimNext("w2", LEASE_MS).orElseThrow()),
                hold(() -> claimer.claimNext("w3", LEASE_MS).orElseThrow()));
        Future<?> first = threads.submit(() -> executions.cancel(ADMIN, run));
        awaitSomeoneBlockedBy(claims.get(0));
        Future<?> second = threads.submit(() -> executions.cancel(ADMIN, run));
        for (Held<ClaimedTask> claim : claims) {
            awaitSomeoneBlockedBy(claim);
            claim.commit();
        }
        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);
        executions.cancel(ADMIN, run); // and once more afterwards

        assertThat(statuses(run)).isEqualTo(Map.of("a", "RUNNING", "b", "RUNNING", "c", "RUNNING", "d", "CANCELLED"));
        assertThat(actions(run)).containsOnlyOnce("EXECUTION_CANCELLED").containsOnlyOnce("TASK_CANCELLED");
    }

    // --- cancel against a result or a recovery, in both orders ----------------------------------

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelAndTheLastResult(boolean resultFirst) throws Exception {
        long run = start(ADMIN, "last", text("a"));
        ClaimedTask last = claimer.claimNext("w1", LEASE_MS).orElseThrow();
        TaskOutcome done = new TaskOutcome.Success("{\"result\":\"A\"}");
        if (resultFirst) {
            Future<?> cancel = inOrder(() -> engine.completeTask(last, done), () -> executions.cancel(ADMIN, run));
            assertThatThrownBy(() -> cancel.get(30, TimeUnit.SECONDS)).hasRootCauseInstanceOf(ApiException.class)
                    .hasMessageContaining("already COMPLETED");
        } else {
            inOrder(() -> cancelled(run), () -> engine.completeTask(last, done)).get(30, TimeUnit.SECONDS);
        }
        assertThat(load(run).status()).isEqualTo(resultFirst ? "COMPLETED" : "CANCELLED");
        assertThat(statuses(run)).isEqualTo(Map.of("a", "SUCCEEDED"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelAndAPermanentFailure(boolean failureFirst) throws Exception {
        long run = start(ADMIN, "fail", alwaysDown("down"), text("a"));
        ClaimedTask down = claimer.claimNext("w1", LEASE_MS).orElseThrow();
        TaskOutcome failure = new TaskOutcome.Failure(false, "BROKEN", "for good");
        if (failureFirst) {
            Future<?> cancel = inOrder(() -> engine.completeTask(down, failure), () -> executions.cancel(ADMIN, run));
            assertThatThrownBy(() -> cancel.get(30, TimeUnit.SECONDS)).hasRootCauseInstanceOf(ApiException.class)
                    .hasMessageContaining("already FAILED");
        } else {
            inOrder(() -> cancelled(run), () -> engine.completeTask(down, failure)).get(30, TimeUnit.SECONDS);
        }
        assertThat(load(run).status()).isEqualTo(failureFirst ? "FAILED" : "CANCELLED");
        assertThat(statuses(run)).isEqualTo(Map.of("down", "FAILED", "a", "CANCELLED"));
        assertThat(task(load(run), "down").errorCategory()).isEqualTo("BROKEN");
    }

    /** RUNNING to RETRY_WAIT is the one change that makes a task claimable again. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelAndAFailureThatWouldBeRetried(boolean failureFirst) throws Exception {
        long run = start(ADMIN, "retry", text("a"));
        ClaimedTask first = claimer.claimNext("w1", LEASE_MS).orElseThrow();
        TaskOutcome failure = new TaskOutcome.Failure(true, "BUSY", "later");
        if (failureFirst) {
            inOrder(() -> engine.completeTask(first, failure), () -> executions.cancel(ADMIN, run)).get(30, TimeUnit.SECONDS);
        } else {
            inOrder(() -> cancelled(run), () -> engine.completeTask(first, failure)).get(30, TimeUnit.SECONDS);
        }
        assertThat(load(run).status()).isEqualTo("CANCELLED");
        assertThat(statuses(run)).isEqualTo(Map.of("a", failureFirst ? "CANCELLED" : "FAILED"));
        assertThat(worker.drain(5)).as("never started again").isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelAndLeaseRecoveryOfATaskThatIsSafeToRepeat(boolean recoveryFirst) throws Exception {
        long run = start(ADMIN, "lease", text("a"), text("b"));
        ClaimedTask lost = claimer.claimNext("w1", LEASE_MS).orElseThrow();
        expireLease(lost.taskId());
        if (recoveryFirst) {
            inOrder(() -> recovered(lost), () -> executions.cancel(ADMIN, run)).get(30, TimeUnit.SECONDS);
        } else {
            inOrder(() -> cancelled(run), () -> recovery.recoverExpired()).get(30, TimeUnit.SECONDS);
        }
        assertThat(load(run).status()).isEqualTo("CANCELLED");
        assertThat(statuses(run)).isEqualTo(Map.of("a", recoveryFirst ? "CANCELLED" : "TIMED_OUT", "b", "CANCELLED"));
        assertThat(engine.completeTask(lost, new TaskOutcome.Success("{\"result\":\"late\"}"))).isFalse();
        assertThat(worker.drain(5)).as("never started again").isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelAndLeaseRecoveryOfATaskThatIsNotSafeToRepeat(boolean recoveryFirst) throws Exception {
        long run = start(ADMIN, "unsafe lease", gate("send"), text("b"));
        executions.decide(MEMBER, load(run).approvals().get(0).id(), true, null);
        ClaimedTask lost = claimer.claimById(taskId(run, "send"), "w1", LEASE_MS).orElseThrow();
        expireLease(lost.taskId());
        if (recoveryFirst) {
            Future<?> cancel = inOrder(() -> recovered(lost), () -> executions.cancel(ADMIN, run));
            assertThatThrownBy(() -> cancel.get(30, TimeUnit.SECONDS)).hasRootCauseInstanceOf(ApiException.class)
                    .hasMessageContaining("already FAILED");
        } else {
            inOrder(() -> cancelled(run), () -> recovery.recoverExpired()).get(30, TimeUnit.SECONDS);
        }
        assertThat(load(run).status()).isEqualTo(recoveryFirst ? "FAILED" : "CANCELLED");
        assertThat(statuses(run)).isEqualTo(Map.of("send", "FAILED", "b", "CANCELLED"));
        assertThat(task(load(run), "send").errorCategory()).isEqualTo("OUTCOME_UNKNOWN");
    }

    // --- the real worker pool, no forced order --------------------------------------------------

    @Test
    void cancelWorksWhileThePoolRunsManyShortTasks() throws Exception {
        long workflow = publish(ADMIN, "wide", texts(25));
        int stoppedMidway = 0;
        for (int round = 0; round < 40; round++) {
            long run = executions.start(ADMIN, workflow, null).executionId();
            pool.fill();
            await("the first task to start", () -> started(run) > 0);
            boolean completed = false;
            try {
                executions.cancel(ADMIN, run);
            } catch (ApiException e) {
                assertThat(e).hasMessageContaining("already COMPLETED");
                completed = true;
            }
            await("pool to be idle", () -> pool.busySlots() == 0);
            assertThat(load(run).status()).isEqualTo(completed ? "COMPLETED" : "CANCELLED");
            assertThat(load(run).tasks()).allSatisfy(t -> assertThat(t.status()).isIn("SUCCEEDED", "CANCELLED"));
            stoppedMidway += !completed && statuses(run).containsValue("CANCELLED") ? 1 : 0;
        }
        assertThat(stoppedMidway).as("rounds in which the cancel really met waiting tasks").isPositive();
    }

    @Test
    void aPermanentFailureIsNeverLostWhileThePoolRunsManyShortTasks() throws Exception {
        List<String> tasks = new ArrayList<>(List.of(texts(24)));
        tasks.add(2, alwaysDown("down"));
        long workflow = publish(ADMIN, "wide failure", tasks.toArray(String[]::new));
        for (int round = 0; round < 40; round++) {
            long run = executions.start(ADMIN, workflow, null).executionId();
            pool.fill();
            await("the failure to be stored", () -> load(run).completedAt() != null);
            await("pool to be idle", () -> pool.busySlots() == 0);
            assertThat(load(run).status()).isEqualTo("FAILED");
            assertThat(task(load(run), "down").errorCategory()).isEqualTo("PROVIDER_UNAVAILABLE");
            assertThat(load(run).tasks()).allSatisfy(t -> assertThat(t.status()).isIn("SUCCEEDED", "CANCELLED", "FAILED"));
        }
    }

    // --- helpers --------------------------------------------------------------------------------

    private static String text(String id) {
        return "{\"id\":\"" + id + "\",\"type\":\"text.transform\",\"params\":{\"operation\":\"UPPERCASE\",\"text\":\"x\"}}";
    }

    private static String[] texts(int count) {
        return IntStream.range(0, count).mapToObj(i -> text("t" + i)).toArray(String[]::new);
    }

    private static String alwaysDown(String id) {
        return "{\"id\":\"" + id + "\",\"type\":\"http.mock\",\"params\":{\"endpoint\":\"unavailable\"},\"maxAttempts\":1}";
    }

    /** Needs an approval, and is not safe to repeat. */
    private static String gate(String id) {
        return "{\"id\":\"" + id + "\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"EMAIL\",\"message\":\"x\"}}";
    }

    private long publish(WorkspaceContext ctx, String name, String... tasks) throws Exception {
        long id = workflows.create(ctx, name, null,
                mapper.readTree("{\"schemaVersion\":1,\"tasks\":[" + String.join(",", tasks) + "]}")).id();
        workflows.publish(ctx, id, null);
        return id;
    }

    private long start(WorkspaceContext ctx, String name, String... tasks) throws Exception {
        return executions.start(ctx, publish(ctx, name, tasks), null).executionId();
    }

    private ExecutionDto load(long run) {
        return executions.get(ADMIN, run);
    }

    private static TaskDto task(ExecutionDto run, String key) {
        return run.tasks().stream().filter(t -> t.taskKey().equals(key)).findFirst().orElseThrow();
    }

    private Map<String, String> statuses(long run) {
        return load(run).tasks().stream().collect(Collectors.toMap(TaskDto::taskKey, TaskDto::status));
    }

    private List<String> actions(long run) {
        return jdbc.queryForList("SELECT action FROM audit_events WHERE execution_id = ? ORDER BY id", String.class, run);
    }

    private long taskId(long run, String key) {
        return jdbc.queryForObject("SELECT id FROM task_executions WHERE execution_id = ? AND task_key = ?", Long.class, run, key);
    }

    private long started(long run) {
        return jdbc.queryForObject("SELECT count(*) FROM task_executions WHERE execution_id = ? AND started_at IS NOT NULL", Long.class, run);
    }

    private void expireLease(long taskId) {
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second' WHERE id = ?", taskId);
    }

    private boolean cancelled(long run) {
        engine.cancel(ADMIN, run);
        return true;
    }

    private boolean recovered(ClaimedTask task) {
        engine.recoverExpiredLease(task.taskId());
        return true;
    }

    private void assertCount(String what, String sql) {
        assertThat(jdbc.queryForObject(sql, Long.class)).as(what).isZero();
    }

    private <T> Held<T> hold(Supplier<T> action) throws Exception {
        return hold(action, false);
    }

    /** Runs the action in its own transaction and returns while that transaction is still open. */
    private <T> Held<T> hold(Supplier<T> action, boolean rollback) throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<T> value = new ArrayList<>();
        int[] pid = new int[1];
        Future<?> end = threads.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            pid[0] = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            value.add(action.get());
            ready.countDown();
            awaitLatch(release);
            if (rollback) {
                tx.setRollbackOnly();
            }
        }));
        while (!ready.await(20, TimeUnit.MILLISECONDS)) {
            if (end.isDone()) {
                end.get(); // throws what went wrong
            }
        }
        Held<T> transaction = new Held<>(value.get(0), pid[0], release, end);
        held.add(transaction);
        return transaction;
    }

    /** Lets the first action finish its work, starts the second, and commits the first once the second waits for it. */
    private Future<?> inOrder(Supplier<Boolean> first, Runnable second) throws Exception {
        Held<Boolean> open = hold(first);
        assertThat(open.value()).isTrue();
        Future<?> waiting = threads.submit(second);
        awaitSomeoneBlockedBy(open);
        open.commit();
        return waiting;
    }

    private <T> T inTime(Supplier<T> action) throws Exception {
        return threads.submit(action::get).get(10, TimeUnit.SECONDS);
    }

    private long blockedBy(int pid) {
        return jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY (pg_blocking_pids(pid))", Long.class, pid);
    }

    private long deadlocks() {
        return jdbc.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
    }

    private void awaitSomeoneBlockedBy(Held<?> transaction) throws InterruptedException {
        await("another transaction to wait for this one", () -> blockedBy(transaction.pid()) > 0);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(60, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for: " + what).isLessThan(deadline);
            Thread.sleep(2);
        }
    }
}
