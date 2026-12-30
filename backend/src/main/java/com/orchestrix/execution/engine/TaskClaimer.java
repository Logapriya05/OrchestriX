package com.orchestrix.execution.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.observability.OrchestrixMetrics;
import com.orchestrix.events.InboxService;
import com.orchestrix.execution.domain.TaskExecution;
import com.orchestrix.execution.domain.TaskExecutionRepository;
import com.orchestrix.execution.domain.WorkflowExecution;
import com.orchestrix.execution.domain.WorkflowExecutionRepository;
import com.orchestrix.tool.ToolRegistry;
import java.time.Duration;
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
 *
 * The run is checked with a scalar subquery, not a join. With a join and a long queue, PostgreSQL
 * could match every waiting task to every running run to return one row (ADR-023). A scalar
 * subquery is not turned into a join, so PostgreSQL can read idx_tasks_claim_order in id order and
 * stop at the first task that can be claimed.
 */
@Component
public class TaskClaimer {

    private static final String CLAIM_SQL = """
            WITH candidate AS (
                SELECT c.id
                FROM task_executions c
                WHERE (c.status = 'READY' OR (c.status = 'RETRY_WAIT' AND c.next_attempt_at <= now()))
                  AND (SELECT e.status = 'RUNNING' AND e.deadline_at > now()
                       FROM workflow_executions e WHERE e.id = c.execution_id)
                  %s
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
            WHERE t.id = (SELECT id FROM candidate) AND t.status IN ('READY', 'RETRY_WAIT')
            RETURNING t.id
            """;

    private final JdbcTemplate jdbc;
    private final TaskExecutionRepository tasks;
    private final WorkflowExecutionRepository executions;
    private final EventRecorder events;
    private final ObjectMapper mapper;
    private final InboxService inbox;
    private final ToolRegistry tools;
    private final OrchestrixMetrics metrics;

    public TaskClaimer(JdbcTemplate jdbc, TaskExecutionRepository tasks, WorkflowExecutionRepository executions,
                       EventRecorder events, ObjectMapper mapper, InboxService inbox, ToolRegistry tools,
                       OrchestrixMetrics metrics) {
        this.metrics = metrics;
        this.tools = tools;
        this.inbox = inbox;
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.executions = executions;
        this.events = events;
        this.mapper = mapper;
    }

    /**
     * Until statistics catch up with a burst, PostgreSQL thinks only a few tasks are waiting and may
     * read and sort them all. These settings end with the transaction and rule that plan out.
     */
    static final String READ_QUEUE_IN_ORDER = "SET LOCAL enable_sort = off; SET LOCAL enable_bitmapscan = off";
    static final String CLAIM_ANY = CLAIM_SQL.formatted("");
    private static final String CLAIM_ONE = CLAIM_SQL.formatted("AND c.id = ?");

    /** Claims the oldest claimable task (poller path). */
    @Transactional
    public Optional<ClaimedTask> claimNext(String workerId, long leaseMs) {
        jdbc.execute(READ_QUEUE_IN_ORDER);
        return load(jdbc.queryForList(CLAIM_ANY, Long.class, workerId, leaseMs), workerId);
    }

    /**
     * Claims one specific task (event path). Same guarantees: if the poller or another consumer
     * already took it, or it is not claimable, nothing happens.
     */
    @Transactional
    public Optional<ClaimedTask> claimById(Long taskId, String workerId, long leaseMs) {
        // Placeholder order follows the SQL text: the CTE's "c.id = ?" comes before the SET clause.
        return load(jdbc.queryForList(CLAIM_ONE, Long.class, taskId, workerId, leaseMs), workerId);
    }

    /**
     * Event path: record the event in the inbox and claim the task in ONE transaction. If the
     * claim fails, the inbox row rolls back too, so Kafka's redelivery gets another try instead
     * of being dropped as a duplicate. A duplicate event returns empty without touching the task.
     */
    @Transactional
    public Optional<ClaimedTask> claimForEvent(String consumer, long eventId, String eventType, Long taskId,
                                               String workerId, long leaseMs) {
        if (!inbox.firstDelivery(consumer, eventId, eventType)) {
            return Optional.empty();
        }
        return claimById(taskId, workerId, leaseMs);
    }

    /**
     * Heartbeat: extends the lease while the tool is still running. Same fencing rule as a
     * completion, so a worker that already lost the task gets false. Bumping the version makes a
     * lease recovery that read the old expiry fail and re-check, instead of taking the task away.
     */
    @Transactional
    public boolean renewLease(ClaimedTask task, long leaseMs) {
        return jdbc.update("""
                UPDATE task_executions
                SET lease_expires_at = now() + (? * INTERVAL '1 millisecond'), version = version + 1
                WHERE id = ? AND status = 'RUNNING' AND lease_owner = ? AND attempt_count = ?""",
                leaseMs, task.taskId(), task.workerId(), task.attempt()) == 1;
    }

    private Optional<ClaimedTask> load(List<Long> claimed, String workerId) {
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        // Loaded after the UPDATE in the same transaction, so these entities reflect the claim.
        TaskExecution task = tasks.findById(claimed.get(0)).orElseThrow();
        WorkflowExecution execution = executions.findById(task.getExecutionId()).orElseThrow();
        Map<String, Object> params = readMap(task.getInputJson());
        Map<String, Map<String, Object>> upstream = new HashMap<>();
        for (TaskExecution dep : tasks.findAllById(task.getDependsOn())) {
            if (dep.getOutputJson() != null) {
                upstream.put(dep.getTaskKey(), readMap(dep.getOutputJson()));
            }
        }
        events.record(execution.getWorkspaceId(), Actor.worker(workerId), "TASK_STARTED", "TASK", task.getId(),
                execution.getId(), Map.of("taskKey", task.getTaskKey(), "status", "RUNNING",
                        "attempt", task.getAttemptCount(), "leaseExpiresAt", task.getLeaseExpiresAt().toString()),
                tools.find(task.getTaskType()).map(tool -> tool.definition().auditOfCall(params)).orElse(Map.of()));
        // A step behind an approval waits for a person, which says nothing about the workers.
        if (task.getAttemptCount() == 1 && task.getDependsOn().isEmpty() && !task.isRequiresApproval()) {
            metrics.firstStepClaimed(Duration.between(execution.getCreatedAt(), task.getStartedAt()));
        }
        return Optional.of(new ClaimedTask(task.getId(), execution.getId(), execution.getWorkspaceId(),
                execution.getRequestedBy(), task.getTaskKey(), task.getTaskType(), params,
                upstream, task.getAttemptCount(), workerId, execution.getTraceParent()));
    }

    private Map<String, Object> readMap(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() { });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt task JSON", e);
        }
    }
}
