package com.orchestrix.execution.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.execution.domain.TaskExecution;
import com.orchestrix.execution.domain.TaskExecutionRepository;
import com.orchestrix.execution.domain.WorkflowExecution;
import com.orchestrix.execution.domain.WorkflowExecutionRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Atomic task claiming in one SQL statement.
 *
 * The CTE picks the oldest claimable task with FOR UPDATE SKIP LOCKED: rows another worker is
 * claiming right now are skipped instead of waited on, so N workers grab N different tasks.
 * The UPDATE then moves it to RUNNING with a lease (owner + expiry), bumps attempt_count and the
 * optimistic-lock version. The extra status condition in the UPDATE is a second guard: a task
 * can never be claimed twice, even if the row changed between selection and update.
 */
@Component
public class TaskClaimer {

    private static final String CLAIM_SQL = """
            WITH candidate AS (
                SELECT c.id
                FROM task_executions c
                JOIN workflow_executions e ON e.id = c.execution_id
                WHERE e.status = 'RUNNING'
                  AND (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
                ORDER BY c.id
                LIMIT 1
                FOR UPDATE OF c SKIP LOCKED
            )
            UPDATE task_executions t
            SET status = 'RUNNING',
                lease_owner = ?,
                lease_expires_at = now() + (? * INTERVAL '1 millisecond'),
                attempt_count = t.attempt_count + 1,
                started_at = COALESCE(t.started_at, now()),
                next_attempt_at = NULL,
                version = t.version + 1
            FROM candidate
            WHERE t.id = candidate.id AND t.status IN ('READY', 'RETRY_WAIT')
            RETURNING t.id
            """;

    private final JdbcTemplate jdbc;
    private final TaskExecutionRepository tasks;
    private final WorkflowExecutionRepository executions;
    private final EventRecorder events;
    private final ObjectMapper mapper;

    public TaskClaimer(JdbcTemplate jdbc, TaskExecutionRepository tasks, WorkflowExecutionRepository executions,
                       EventRecorder events, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.executions = executions;
        this.events = events;
        this.mapper = mapper;
    }

    @Transactional
    public Optional<ClaimedTask> claimNext(String workerId, long leaseMs) {
        List<Long> claimed = jdbc.queryForList(CLAIM_SQL, Long.class, workerId, leaseMs);
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        // Loaded after the UPDATE in the same transaction, so these entities reflect the claim.
        TaskExecution task = tasks.findById(claimed.get(0)).orElseThrow();
        WorkflowExecution execution = executions.findById(task.getExecutionId()).orElseThrow();
        Map<String, Map<String, Object>> upstream = new HashMap<>();
        for (TaskExecution dep : tasks.findAllById(task.getDependsOn())) {
            if (dep.getOutputJson() != null) {
                upstream.put(dep.getTaskKey(), readMap(dep.getOutputJson()));
            }
        }
        events.record(execution.getWorkspaceId(), Actor.worker(workerId), "TASK_STARTED", "TASK", task.getId(),
                execution.getId(), Map.of("taskKey", task.getTaskKey(), "status", "RUNNING",
                        "attempt", task.getAttemptCount(), "leaseExpiresAt", task.getLeaseExpiresAt().toString()));
        return Optional.of(new ClaimedTask(task.getId(), execution.getId(), execution.getWorkspaceId(),
                execution.getRequestedBy(), task.getTaskKey(), task.getTaskType(), readMap(task.getInputJson()),
                upstream, task.getAttemptCount(), workerId));
    }

    private Map<String, Object> readMap(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() { });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt task JSON", e);
        }
    }
}
