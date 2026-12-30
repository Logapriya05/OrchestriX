package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.ExecutionDtos.ApprovalDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.schedule.ScheduleDtos.CreateScheduleRequest;
import com.orchestrix.schedule.ScheduleDtos.UpdateScheduleRequest;
import com.orchestrix.schedule.ScheduleJob;
import com.orchestrix.schedule.ScheduleService;
import com.orchestrix.workflow.WorkflowService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Nobody approves a run after deciding what it does or that it runs (ADR-053). Everybody here has the highest role. */
class ApprovalRuleIT extends IntegrationTestBase {

    private static final WorkspaceContext AUTHOR = person(1);
    private static final WorkspaceContext SECOND = person(2);
    private static final WorkspaceContext THIRD = person(3);
    private static final WorkspaceContext FOURTH = person(900);

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired ScheduleService schedules;
    @Autowired ScheduleJob job;
    @Autowired ObjectMapper mapper;

    private static WorkspaceContext person(long userId) {
        return new WorkspaceContext(1L, userId, WorkspaceRole.ADMIN);
    }

    @BeforeEach
    void aFourthAccount() {
        jdbc.update("INSERT INTO users (id, email, password_hash, display_name) VALUES (900, 'fourth@test.local', 'x', 'Fourth') ON CONFLICT DO NOTHING");
    }

    private JsonNode notifyDefinition(String message) throws Exception {
        return mapper.readTree("{\"schemaVersion\":1,\"tasks\":[{\"id\":\"send\",\"type\":\"notify.mock\",\"params\":{\"channel\":\"EMAIL\",\"message\":\""
                + message + "\"}}]}");
    }

    private long workflow(WorkspaceContext author, WorkspaceContext publisher) throws Exception {
        long id = workflows.create(author, "wf " + System.nanoTime(), null, notifyDefinition("x")).id();
        workflows.publish(publisher, id, null);
        return id;
    }

    private long start(WorkspaceContext who, long workflow) {
        return executions.start(who, workflow, null).executionId();
    }

    private ApprovalDto pending(WorkspaceContext viewer, long run) {
        return executions.get(viewer, run).approvals().stream().filter(a -> a.status().equals("PENDING")).findFirst().orElseThrow();
    }

    /** The page shows the same reason that the decision gives, before anyone presses the button. */
    private void assertRefused(WorkspaceContext who, long run, String reason) {
        ApprovalDto approval = pending(who, run);
        assertThat(approval.refusal()).startsWith(reason);
        assertThatThrownBy(() -> executions.decide(who, approval.id(), true, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(403))
                .hasMessage(approval.refusal());
        assertThat(pending(who, run).status()).isEqualTo("PENDING");
    }

    private void assertApproves(WorkspaceContext who, long run) {
        ApprovalDto approval = pending(who, run);
        assertThat(approval.refusal()).isNull();
        assertThatCode(() -> executions.decide(who, approval.id(), true, null)).doesNotThrowAnyException();
    }

    @Test
    void theAuthorAndThePublisherOfTheVersionCannotApproveItsRuns() throws Exception {
        long run = start(THIRD, workflow(AUTHOR, SECOND));

        assertRefused(THIRD, run, "You started this run");
        assertRefused(AUTHOR, run, "You wrote this version");
        assertRefused(SECOND, run, "You published this version");
        assertApproves(FOURTH, run);
    }

    @Test
    void onlyTheVersionThatRunsCounts() throws Exception {
        long workflow = workflow(AUTHOR, AUTHOR);
        long oldRun = start(THIRD, workflow);
        workflows.addVersion(SECOND, workflow, notifyDefinition("changed"));
        workflows.publish(SECOND, workflow, null);
        long newRun = start(THIRD, workflow);

        assertRefused(AUTHOR, oldRun, "You wrote this version");
        assertApproves(SECOND, oldRun);
        assertRefused(SECOND, newRun, "You wrote this version");
        assertApproves(AUTHOR, newRun);
    }

    @Test
    void whoeverChangedAScheduleCannotApproveTheRunsItStarts() throws Exception {
        long schedule = schedules.create(SECOND, new CreateScheduleRequest(workflow(AUTHOR, AUTHOR), "0 9 * * *", "UTC")).id();
        schedules.update(THIRD, schedule, new UpdateScheduleRequest("0 10 * * *", null, null));
        jdbc.update("UPDATE workflow_schedules SET next_fire_at = now() - interval '1 second' WHERE id = ?", schedule);
        assertThat(job.fireDue()).isEqualTo(1);
        long run = jdbc.queryForObject("SELECT id FROM workflow_executions WHERE schedule_id = ?", Long.class, schedule);
        schedules.delete(SECOND, schedule); // the run remembers it without the schedule

        assertRefused(SECOND, run, "You started this run"); // the creator
        assertRefused(THIRD, run, "You changed the schedule");
        assertApproves(FOURTH, run);
    }

    @Test
    void aLaterRetryDoesNotFreeAnEarlierPersonWhoOverruledTheRejection() throws Exception {
        long run = start(AUTHOR, workflow(AUTHOR, AUTHOR));
        executions.decide(SECOND, pending(SECOND, run).id(), false, "no");
        executions.retry(THIRD, run);
        executions.decide(AUTHOR, pending(AUTHOR, run).id(), false, "stop again");
        executions.retry(FOURTH, run);

        assertRefused(THIRD, run, "You retried this run");
        assertRefused(FOURTH, run, "You retried this run");
        assertApproves(SECOND, run); // may change their own mind
    }

    @Test
    void theOneWhoRejectedCannotFreeTheOverrulerByRetrying() throws Exception {
        long run = start(AUTHOR, workflow(AUTHOR, AUTHOR));
        executions.decide(SECOND, pending(SECOND, run).id(), false, "no");
        executions.retry(THIRD, run);
        executions.decide(SECOND, pending(SECOND, run).id(), false, "still no");
        executions.retry(SECOND, run);

        assertRefused(THIRD, run, "You retried this run");
    }

    @Test
    void everyoneMayStillReject() throws Exception {
        long run = start(AUTHOR, workflow(AUTHOR, AUTHOR));
        executions.decide(AUTHOR, pending(AUTHOR, run).id(), false, "changed my mind");
        assertThat(executions.get(AUTHOR, run).status()).isEqualTo("FAILED");
        assertThat(executions.get(AUTHOR, run).approvals().get(0).refusal()).as("nothing left to decide").isNull();
    }
}
