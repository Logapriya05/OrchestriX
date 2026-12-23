package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.RetentionJob;
import com.orchestrix.execution.engine.TaskClaimer;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.workflow.WorkflowService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Kafka is off here, so old outbox events go even though they were never published. */
class RetentionIT extends IntegrationTestBase {

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskWorker worker;
    @Autowired TaskClaimer claimer;
    @Autowired RetentionJob retention;
    @Autowired ObjectMapper mapper;

    private long publish() throws Exception {
        long wf = workflows.create(ADMIN, "retention", null, mapper.readTree("""
                {"schemaVersion":1,"tasks":[
                  {"id":"a","type":"text.transform","params":{"operation":"TRIM","text":"x"}},
                  {"id":"b","type":"notify.mock","params":{"channel":"EMAIL","message":"x"},"dependsOn":["a"]}]}""")).id();
        workflows.publish(ADMIN, wf, null);
        return wf;
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void deletesOnlyFinishedRunsPastTheLimitWithEverythingThatBelongsToThem() throws Exception {
        long wf = publish();
        long old = executions.start(ADMIN, wf, null).executionId();
        worker.drain(5);
        executions.decide(MEMBER, executions.get(ADMIN, old).approvals().get(0).id(), true, null);
        worker.drain(5);
        long recent = executions.start(ADMIN, wf, null).executionId();
        executions.cancel(ADMIN, recent);
        long waiting = executions.start(ADMIN, wf, null).executionId();
        worker.drain(5);
        jdbc.update("UPDATE workflow_executions SET completed_at = now() - interval '91 days' WHERE id = ?", old);
        jdbc.update("UPDATE workflow_executions SET created_at = now() - interval '91 days' WHERE id = ?", waiting);

        assertThat(retention.purge().runs()).isEqualTo(1);

        assertThat(jdbc.queryForList("SELECT id FROM workflow_executions ORDER BY id", Long.class)).containsExactly(recent, waiting);
        assertThat(count("task_executions")).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE execution_id = ?", Long.class, old)).isZero();
        assertThat(executions.get(ADMIN, waiting).status()).isEqualTo("WAITING_FOR_APPROVAL");
        assertThat(count("workflow_versions")).as("workflows are never deleted").isEqualTo(1);
    }

    @Test
    void aCancelledRunIsKeptWhileOneOfItsToolsStillRuns() throws Exception {
        long run = executions.start(ADMIN, publish(), null).executionId();
        claimer.claimNext("w", 60_000).orElseThrow();
        executions.cancel(ADMIN, run);
        jdbc.update("UPDATE workflow_executions SET completed_at = now() - interval '91 days'");
        assertThat(retention.purge().runs()).isZero();
    }

    @Test
    void deletesOldEventsAndKeepsNewOnes() throws Exception {
        publish();
        executions.start(ADMIN, 1L, null);
        long before = count("outbox_events");
        jdbc.update("UPDATE outbox_events SET created_at = now() - interval '15 days' WHERE id = (SELECT min(id) FROM outbox_events)");
        jdbc.update("INSERT INTO inbox_events (consumer_name, event_id, event_type, processed_at) VALUES ('c', 1, 'X', now() - interval '15 days'), ('c', 2, 'X', now())");

        RetentionJob.Result result = retention.purge();

        assertThat(result.outboxEvents()).isEqualTo(1);
        assertThat(result.inboxEvents()).isEqualTo(1);
        assertThat(count("outbox_events")).isEqualTo(before - 1);
    }
}
