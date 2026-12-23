package com.orchestrix.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionDtos.TimelineEntry;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.it.IntegrationTestBase;
import com.orchestrix.tool.ToolAudit;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolOutput;
import com.orchestrix.workflow.WorkflowService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;

/** Parallel tasks on one node, and lease renewal. Uses a test-only tool that sleeps, and a lease shorter than its sleep. */
@TestPropertySource(properties = {
        "orchestrix.worker.concurrency=4",
        "orchestrix.worker.lease-duration-ms=900"
})
class WorkerPoolIT extends IntegrationTestBase {

    @TestConfiguration
    static class SleepToolConfig {
        @Bean
        SleepTool sleepTool() {
            return new SleepTool();
        }
    }

    static class SleepTool implements ToolHandler {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger interrupted = new AtomicInteger();

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("test.sleep", 1, "Sleeps", WorkspaceRole.MEMBER, false, Duration.ofSeconds(10), true, 0,
                    ToolOutput.result(ToolOutput.Type.TEXT, "Done"), Map.of("ms", "how long"), Map.of(), ToolAudit.NONE);
        }

        @Override
        public List<String> validateParams(Map<String, Object> params) {
            return List.of();
        }

        @Override
        public Map<String, Object> execute(ToolContext context) {
            runs.incrementAndGet();
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                Thread.sleep(((Number) context.params().get("ms")).longValue());
                return Map.of("result", "slept");
            } catch (InterruptedException e) {
                interrupted.incrementAndGet();
                return Map.of("result", "interrupted");
            } finally {
                active.decrementAndGet();
            }
        }
    }

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ExecutionEngine engine;
    @Autowired TaskClaimer claimer;
    @Autowired TaskWorker worker;
    @Autowired WorkerPool pool;
    @Autowired LeaseRecoveryJob recovery;
    @Autowired OrchestrixProperties properties;
    @Autowired OrchestrixMetrics metrics;
    @Autowired SleepTool sleepTool;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void resetTool() {
        sleepTool.maxActive.set(0);
        sleepTool.runs.set(0);
        sleepTool.interrupted.set(0);
    }

    private long publish(String name, String tasksJson) throws Exception {
        long wf = workflows.create(ADMIN, name, null, mapper.readTree("{\"schemaVersion\":1,\"tasks\":" + tasksJson + "}")).id();
        workflows.publish(ADMIN, wf, null);
        return wf;
    }

    private long start(long workflowId) {
        return executions.start(ADMIN, workflowId, null).executionId();
    }

    private static String sleep(String id, long ms, String... dependsOn) {
        String deps = List.of(dependsOn).stream().map(d -> "\"" + d + "\"").collect(Collectors.joining(","));
        return "{\"id\":\"" + id + "\",\"type\":\"test.sleep\",\"params\":{\"ms\":" + ms + "},\"dependsOn\":[" + deps + "]}";
    }

    private ExecutionDto load(long executionId) {
        return executions.get(ADMIN, executionId);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for: " + what).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    private void awaitIdle() throws InterruptedException {
        await("pool to be idle", () -> pool.busySlots() == 0);
    }

    @Test
    void independentTasksRunInParallelUpToTheLimit() throws Exception {
        String tasks = IntStream.range(0, 8).mapToObj(i -> sleep("t" + i, 400)).collect(Collectors.joining(",", "[", "]"));
        long ex = start(publish("wide", tasks));

        pool.fill();
        assertThat(pool.busySlots()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_executions WHERE status = 'RUNNING'", Long.class))
                .as("only as many claims as free slots").isEqualTo(4);

        await("run to complete", () -> load(ex).status().equals("COMPLETED")); // no further poll needed
        awaitIdle();
        assertThat(sleepTool.maxActive).hasValue(4);
        assertThat(sleepTool.runs).hasValue(8);
        assertThat(load(ex).tasks()).extracting(TaskDto::attemptCount).containsOnly(1);
    }

    @Test
    void finishedTaskStartsItsDependentsWithoutWaitingForThePoll() throws Exception {
        long ex = start(publish("chain", "[" + sleep("a", 10) + "," + sleep("b", 10, "a") + "," + sleep("c", 10, "a")
                + "," + sleep("d", 10, "b", "c") + "]"));
        pool.fill(); // once
        await("run to complete", () -> load(ex).status().equals("COMPLETED"));
        awaitIdle();
        assertThat(sleepTool.runs).hasValue(4); // the join task ran once
    }

    @Test
    void manyRunsWithRetriesAndFailuresAllReachTheRightEnd() throws Exception {
        long good = publish("good", """
                [{"id":"f","type":"http.mock","params":{"endpoint":"flaky"},"maxAttempts":3},
                 {"id":"x","type":"text.transform","params":{"operation":"TRIM","text":"x"}},
                 {"id":"y","type":"text.transform","params":{"operation":"TRIM","inputFrom":"x"},"dependsOn":["x","f"]}]""");
        long bad = publish("bad", """
                [{"id":"down","type":"http.mock","params":{"endpoint":"unavailable"},"maxAttempts":1},
                 {"id":"p","type":"text.transform","params":{"operation":"TRIM","text":"p"}},
                 {"id":"q","type":"text.transform","params":{"operation":"TRIM","text":"q"},"dependsOn":["down"]}]""");
        List<Long> goodRuns = new ArrayList<>();
        List<Long> badRuns = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            goodRuns.add(start(good));
            badRuns.add(start(bad));
        }
        await("all runs to end", () -> {
            pool.fill();
            recovery.recoverExpired();
            return jdbc.queryForObject("SELECT count(*) FROM workflow_executions WHERE completed_at IS NULL", Long.class) == 0;
        });
        awaitIdle();
        assertThat(goodRuns).allSatisfy(id -> assertThat(load(id).status()).isEqualTo("COMPLETED"));
        assertThat(badRuns).allSatisfy(id -> assertThat(load(id).status()).isEqualTo("FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE action = 'STALE_RESULT_DISCARDED'", Long.class)).isZero();
    }

    @Test
    void heartbeatKeepsALongTaskFromBeingTakenAway() throws Exception {
        long ex = start(publish("long", "[" + sleep("slow", 2500) + "]")); // almost three times the lease
        pool.fill();
        await("run to complete", () -> {
            assertThat(recovery.recoverExpired()).isZero();
            return load(ex).status().equals("COMPLETED");
        });
        awaitIdle();
        assertThat(sleepTool.runs).hasValue(1);
        assertThat(load(ex).tasks().get(0).attemptCount()).isEqualTo(1);
    }

    @Test
    void toolIsStoppedAndItsResultDiscardedWhenTheLeaseIsLost() throws Exception {
        long ex = start(publish("lost", "[" + sleep("slow", 8000) + "]"));
        pool.fill();
        await("tool to start", () -> sleepTool.active.get() == 1);
        // Another worker took the task over (as after a long pause of this process).
        jdbc.update("UPDATE task_executions SET lease_owner = 'other', attempt_count = 2, version = version + 1,"
                + " lease_expires_at = now() + interval '1 minute' WHERE execution_id = ?", ex);
        awaitIdle();
        await("tool to stop", () -> sleepTool.active.get() == 0);
        assertThat(sleepTool.interrupted).hasValue(1);
        TaskDto task = load(ex).tasks().get(0);
        assertThat(task.status()).isEqualTo("RUNNING");
        assertThat(task.leaseOwner()).isEqualTo("other");
        assertThat(executions.timeline(ADMIN, ex)).extracting(TimelineEntry::action).contains("STALE_RESULT_DISCARDED");
    }

    @Test
    void expiredLeaseCanBeRenewedOnlyWhileTheWorkerStillOwnsTheTask() throws Exception {
        start(publish("renew", "[{\"id\":\"s\",\"type\":\"test.sleep\",\"params\":{\"ms\":1},\"maxAttempts\":2}]"));
        ClaimedTask claim = claimer.claimNext("w#1", 60_000).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second'");
        assertThat(claimer.renewLease(claim, 60_000)).isTrue(); // recovery has not taken it yet
        assertThat(recovery.recoverExpired()).isZero();

        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second'");
        assertThat(recovery.recoverExpired()).isEqualTo(1);
        assertThat(claimer.renewLease(claim, 60_000)).isFalse();
    }

    /** An operator retry resets the attempt count, so (process, attempt) alone would repeat. */
    @Test
    void stuckSlotCannotCompleteTheTaskForAnotherSlotOfTheSameNode() throws Exception {
        long ex = start(publish("stuck", "[{\"id\":\"s\",\"type\":\"test.sleep\",\"params\":{\"ms\":1},\"maxAttempts\":1}]"));
        ClaimedTask stuck = claimer.claimNext("node#1", 60_000).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_expires_at = now() - interval '1 second'");
        recovery.recoverExpired();
        executions.retry(ADMIN, ex);
        ClaimedTask second = claimer.claimNext("node#2", 60_000).orElseThrow();
        assertThat(second.attempt()).isEqualTo(stuck.attempt());

        assertThat(engine.completeTask(stuck, new TaskOutcome.Success("{\"result\":\"late\"}"))).isFalse();
        assertThat(engine.completeTask(second, new TaskOutcome.Success("{\"result\":\"right\"}"))).isTrue();
        assertThat(load(ex).tasks().get(0).output().path("result").asText()).isEqualTo("right");
    }

    @Test
    void shutdownWaitsForRunningTasksAndClaimsNothingNew() throws Exception {
        long ex = start(publish("stop", "[" + sleep("a", 700) + "," + sleep("b", 10, "a") + "]"));
        WorkerPool stopping = new WorkerPool(worker, properties, metrics);
        stopping.fill();
        stopping.shutdown();
        ExecutionDto run = load(ex);
        assertThat(run.tasks()).extracting(TaskDto::status).containsExactly("SUCCEEDED", "READY");
        assertThat(sleepTool.interrupted).hasValue(0);
    }
}
