package com.orchestrix.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.orchestrix.it.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** What the claim query picks, and that it does not read the whole queue to pick it (ADR-023). */
class ClaimQueryIT extends IntegrationTestBase {

    @Autowired TaskClaimer claimer;
    @Autowired TransactionTemplate transaction;

    @BeforeEach
    void workflow() {
        jdbc.update("INSERT INTO workflow_definitions (id, workspace_id, name, created_by) VALUES (1, 1, 'claims', 1)");
        jdbc.update("""
                INSERT INTO workflow_versions (id, workflow_id, version_number, definition_json, schema_version, status, created_by)
                VALUES (1, 1, 1, '{}', 1, 'PUBLISHED', 1)""");
    }

    /** Adds runs with one task each and returns the id of the last task. */
    private long queue(int runs, String runStatus, String deadline, String taskStatus, String nextAttempt) {
        jdbc.update("""
                WITH runs AS (
                    INSERT INTO workflow_executions (workspace_id, workflow_id, workflow_version_id, requested_by, status, deadline_at)
                    SELECT 1, 1, 1, 1, ?, now() + ?::interval FROM generate_series(1, ?) RETURNING id
                )
                INSERT INTO task_executions (execution_id, task_key, task_type, input_json, status, max_attempts, next_attempt_at)
                SELECT id, 'a', 'text.transform', '{}', ?, 3, now() + ?::interval FROM runs""",
                runStatus, deadline, runs, taskStatus, nextAttempt);
        return jdbc.queryForObject("SELECT max(id) FROM task_executions", Long.class);
    }

    @Test
    void claimsTheOldestTaskThatIsAllowedToRun() {
        queue(1, "FAILED", "1 hour", "READY", null);
        queue(1, "RUNNING", "-1 second", "READY", null);
        queue(1, "RUNNING", "1 hour", "RETRY_WAIT", "1 hour");
        queue(1, "RUNNING", "1 hour", "BLOCKED", null);
        long retryDue = queue(1, "RUNNING", "1 hour", "RETRY_WAIT", "-1 second");
        long ready = queue(1, "RUNNING", "1 hour", "READY", null);

        assertThat(claimer.claimNext("w", 60_000).orElseThrow().taskId()).isEqualTo(retryDue);
        assertThat(claimer.claimNext("w", 60_000).orElseThrow().taskId()).isEqualTo(ready);
        assertThat(claimer.claimNext("w", 60_000)).isEmpty();
    }

    /** The hard case: statistics from before the burst say that nothing is waiting. */
    @Test
    void longQueueIsReadInOrderEvenWithOldStatistics() {
        queue(400, "COMPLETED", "1 hour", "SUCCEEDED", null);
        jdbc.execute("ANALYZE workflow_executions");
        jdbc.execute("ANALYZE task_executions");
        queue(2000, "RUNNING", "1 hour", "READY", null);

        String plan = transaction.execute(tx -> {
            jdbc.execute(TaskClaimer.READ_QUEUE_IN_ORDER);
            return String.join("\n", jdbc.queryForList("EXPLAIN (ANALYZE) " + TaskClaimer.CLAIM_ANY, String.class, "w", 60_000L));
        });

        assertThat(plan).contains("Index Scan using idx_tasks_claim_order").doesNotContain("Sort", "Bitmap", "Seq Scan")
                .doesNotContain("rows=2000 loops=1)");
    }
}
