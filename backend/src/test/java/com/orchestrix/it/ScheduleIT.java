package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.ExecutionSummary;
import com.orchestrix.execution.ExecutionDtos.TimelineEntry;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.schedule.ScheduleDtos.CreateScheduleRequest;
import com.orchestrix.schedule.ScheduleDtos.ScheduleDto;
import com.orchestrix.schedule.ScheduleDtos.UpdateScheduleRequest;
import com.orchestrix.schedule.ScheduleJob;
import com.orchestrix.schedule.ScheduleService;
import com.orchestrix.workflow.WorkflowService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;

/** Cron schedules. Tests move next_fire_at into the past instead of waiting for the clock. */
@TestPropertySource(properties = "orchestrix.schedules.max-per-workspace=3")
class ScheduleIT extends IntegrationTestBase {

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ScheduleService schedules;
    @Autowired ScheduleJob job;
    @Autowired TaskWorker worker;
    @Autowired ObjectMapper mapper;

    private long workflow(String name, boolean publish) throws Exception {
        long id = workflows.create(ADMIN, name, null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[{"id":"a","type":"text.transform","params":{"operation":"TRIM","text":"x"}}]}""")).id();
        if (publish) {
            workflows.publish(ADMIN, id, null);
        }
        return id;
    }

    private ScheduleDto schedule(WorkspaceContext ctx, long workflowId) {
        return schedules.create(ctx, new CreateScheduleRequest(workflowId, "0 9 * * *", "Asia/Kolkata"));
    }

    private void makeDue(long scheduleId, String ago) {
        jdbc.update("UPDATE workflow_schedules SET next_fire_at = now() - ?::interval WHERE id = ?", ago, scheduleId);
    }

    private ScheduleDto load(long scheduleId) {
        return schedules.list(ADMIN).stream().filter(s -> s.id().equals(scheduleId)).findFirst().orElseThrow();
    }

    @Test
    void dueScheduleStartsOneRunAsItsCreatorAndMovesOn() throws Exception {
        long wf = workflow("daily", true);
        ScheduleDto s = schedule(MEMBER, wf);
        assertThat(s.nextFireAt()).isAfter(Instant.now());
        assertThat(job.fireDue()).isZero(); // not due yet

        makeDue(s.id(), "1 second");
        Instant fireTime = load(s.id()).nextFireAt();
        assertThat(job.fireDue()).isEqualTo(1);
        assertThat(job.fireDue()).isZero();

        List<ExecutionSummary> runs = executions.listForWorkflow(ADMIN, wf);
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).scheduledFor()).isEqualTo(fireTime);
        assertThat(runs.get(0).requestedBy()).isEqualTo(MEMBER.userId());
        TimelineEntry started = executions.timeline(ADMIN, runs.get(0).id()).get(0);
        assertThat(started.actorLabel()).isEqualTo("scheduler");
        assertThat(started.details().path("scheduleId").asLong()).isEqualTo(s.id());
        assertThat(load(s.id()).nextFireAt()).isEqualTo(s.nextFireAt());
        assertThat(load(s.id()).lastFiredAt()).isNotNull();

        worker.drain(5);
        assertThat(executions.get(ADMIN, runs.get(0).id()).status()).isEqualTo("COMPLETED");
    }

    @Test
    void severalNodesFireEachTimeOnce() throws Exception {
        long wf = workflow("race", true);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ids.add(schedule(ADMIN, wf).id());
        }
        for (int round = 1; round <= 5; round++) {
            for (long id : ids) {
                makeDue(id, round + " seconds");
            }
            CountDownLatch go = new CountDownLatch(1);
            int started = 0;
            try (var threads = Executors.newFixedThreadPool(4)) {
                List<Future<Integer>> nodes = new ArrayList<>();
                Callable<Integer> node = () -> {
                    go.await();
                    return job.fireDue();
                };
                for (int i = 0; i < 4; i++) {
                    nodes.add(threads.submit(node));
                }
                go.countDown();
                for (Future<Integer> n : nodes) {
                    started += n.get();
                }
            }
            started += job.fireDue(); // nothing may be left behind either
            assertThat(started).isEqualTo(3);
        }
        assertThat(executions.listForWorkflow(ADMIN, wf)).hasSize(15);
    }

    @Test
    void databaseRefusesASecondRunForTheSameFireTime() throws Exception {
        long wf = workflow("unique", true);
        long id = schedule(ADMIN, wf).id();
        makeDue(id, "1 second");
        job.fireDue();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO workflow_executions (workspace_id, workflow_id, workflow_version_id, requested_by, status,
                                                 schedule_id, scheduled_for)
                SELECT workspace_id, workflow_id, workflow_version_id, requested_by, 'COMPLETED', schedule_id, scheduled_for
                FROM workflow_executions""")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aFireTimeThatHasAlreadyRunIsSkippedAndTheScheduleMovesOn() throws Exception {
        long wf = workflow("same time again", true);
        long id = schedule(ADMIN, wf).id();
        makeDue(id, "1 second");
        Instant used = load(id).nextFireAt();
        assertThat(job.fireDue()).isEqualTo(1);

        // What an edit on a node whose clock runs behind can store.
        jdbc.update("""
                UPDATE workflow_schedules SET next_fire_at =
                    (SELECT scheduled_for FROM workflow_executions WHERE schedule_id = ?) WHERE id = ?""", id, id);
        assertThat(load(id).nextFireAt()).isEqualTo(used);

        assertThat(job.fireDue()).isZero();
        assertThat(executions.listForWorkflow(ADMIN, wf)).hasSize(1);
        assertThat(load(id).nextFireAt()).isAfter(Instant.now());

        makeDue(id, "1 second"); // and the next new time runs again
        assertThat(job.fireDue()).isEqualTo(1);
    }

    /** Four nodes poll at once after a fire time that has already run came back. In every second round a person edits too. */
    @Test
    void aUsedFireTimeIsSkippedOnceWhileNodesPollAndAPersonEdits() throws Exception {
        long wf = workflow("used time, many nodes", true);
        ScheduleDto s = schedule(ADMIN, wf);
        for (int round = 1; round <= 10; round++) {
            makeDue(s.id(), round + " seconds");
            assertThat(job.fireDue()).isEqualTo(1);
            jdbc.update("""
                    UPDATE workflow_schedules SET next_fire_at =
                        (SELECT max(scheduled_for) FROM workflow_executions WHERE schedule_id = ?) WHERE id = ?""", s.id(), s.id());

            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> nodes = new ArrayList<>();
            try (var threads = Executors.newFixedThreadPool(5)) {
                for (int i = 0; i < 4; i++) {
                    nodes.add(threads.submit(() -> {
                        go.await();
                        return job.fireDue() + job.fireDue();
                    }));
                }
                if (round % 2 == 0) {
                    nodes.add(threads.submit(() -> {
                        go.await();
                        schedules.update(ADMIN, s.id(), new UpdateScheduleRequest("0 9 * * *", null, true));
                        return 0;
                    }));
                }
                go.countDown();
            }
            for (Future<Integer> node : nodes) {
                assertThat(node.get()).isZero(); // the used time starts nothing on any node
            }
            assertThat(executions.listForWorkflow(ADMIN, wf)).hasSize(round);
            // Not stuck in the past, and the next real time was not skipped.
            assertThat(load(s.id()).nextFireAt()).isEqualTo(s.nextFireAt());
            assertThat(load(s.id()).lastError()).isNull();
        }
    }

    @Test
    void missedFireTimesAreCaughtUpWithASingleRun() throws Exception {
        long wf = workflow("downtime", true);
        ScheduleDto s = schedules.create(ADMIN, new CreateScheduleRequest(wf, "* * * * *", "UTC"));
        makeDue(s.id(), "3 hours");
        assertThat(job.fireDue()).isEqualTo(1);
        assertThat(job.fireDue()).isZero();
        assertThat(load(s.id()).nextFireAt()).isAfter(Instant.now().minusSeconds(1));
        assertThat(executions.listForWorkflow(ADMIN, wf)).hasSize(1);
    }

    @Test
    void failedFireStoresTheReasonStartsNothingAndTriesAgainNextTime() throws Exception {
        long wf = workflow("no-access", true);
        ScheduleDto s = schedule(MEMBER, wf);
        jdbc.update("DELETE FROM workspace_members WHERE user_id = 2");
        makeDue(s.id(), "1 second");
        assertThat(job.fireDue()).isZero();

        ScheduleDto failed = load(s.id());
        assertThat(failed.lastError()).contains("no longer has access");
        assertThat(failed.enabled()).isTrue();
        assertThat(failed.nextFireAt()).isEqualTo(s.nextFireAt());
        assertThat(executions.listForWorkflow(ADMIN, wf)).isEmpty();

        jdbc.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (1, 2, 'MEMBER')");
        makeDue(s.id(), "1 second");
        assertThat(job.fireDue()).isEqualTo(1);
        assertThat(load(s.id()).lastError()).isNull();
    }

    @Test
    void disabledScheduleDoesNotFireAndDoesNotCatchUpWhenEnabledAgain() throws Exception {
        long id = schedule(ADMIN, workflow("pause", true)).id();
        makeDue(id, "1 hour");
        ScheduleDto off = schedules.update(ADMIN, id, new UpdateScheduleRequest(null, null, false));
        assertThat(off.nextFireAt()).isNull();
        assertThat(job.fireDue()).isZero();
        ScheduleDto on = schedules.update(ADMIN, id, new UpdateScheduleRequest("30 6 * * *", null, true));
        assertThat(on.cron()).isEqualTo("30 6 * * *");
        assertThat(on.timezone()).isEqualTo("Asia/Kolkata");
        assertThat(on.nextFireAt()).isAfter(Instant.now());
        assertThat(job.fireDue()).isZero();
    }

    @Test
    void deletingAScheduleKeepsItsRuns() throws Exception {
        long wf = workflow("delete", true);
        long id = schedule(ADMIN, wf).id();
        makeDue(id, "1 second");
        job.fireDue();
        schedules.delete(ADMIN, id);
        assertThat(schedules.list(ADMIN)).isEmpty();
        assertThat(executions.listForWorkflow(ADMIN, wf)).singleElement()
                .satisfies(r -> assertThat(r.scheduledFor()).isNotNull());
    }

    @Test
    void invalidSettingsAndTooManySchedulesAreRefused() throws Exception {
        long wf = workflow("limits", true);
        assertThatThrownBy(() -> schedules.create(ADMIN, new CreateScheduleRequest(wf, "nope", "UTC")))
                .isInstanceOf(ApiException.class).hasMessageContaining("five fields");
        assertThatThrownBy(() -> schedules.create(ADMIN, new CreateScheduleRequest(wf, "0 0 31 2 *", "UTC")))
                .isInstanceOf(ApiException.class).hasMessageContaining("never fires");
        long draft = workflow("draft", false);
        assertThatThrownBy(() -> schedule(ADMIN, draft)).hasMessageContaining("no published version");
        for (int i = 0; i < 3; i++) {
            schedule(ADMIN, wf);
        }
        assertThatThrownBy(() -> schedule(ADMIN, wf)).hasMessageContaining("maximum of 3");
    }

    @Test
    void schedulesAreIsolatedByWorkspaceAndProtectedByRole() throws Exception {
        long wf = workflow("private", true);
        long id = schedule(ADMIN, wf).id();
        UpdateScheduleRequest off = new UpdateScheduleRequest(null, null, false);
        assertThatThrownBy(() -> schedule(OUTSIDER, wf)).hasMessageContaining("not found");
        assertThatThrownBy(() -> schedules.update(OUTSIDER, id, off)).hasMessageContaining("not found");
        assertThatThrownBy(() -> schedules.delete(OUTSIDER, id)).hasMessageContaining("not found");
        assertThat(schedules.list(OUTSIDER)).isEmpty();
        assertThatThrownBy(() -> schedules.update(MEMBER, id, off)).hasMessageContaining("Only the creator");
        long own = schedule(MEMBER, wf).id();
        assertThat(schedules.update(MEMBER, own, off).enabled()).isFalse();
        schedules.delete(ADMIN, own); // an operator or admin may manage everyone's
    }
}
