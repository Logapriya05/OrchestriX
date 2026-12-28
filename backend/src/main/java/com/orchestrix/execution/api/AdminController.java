package com.orchestrix.execution.api;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.execution.ExecutionDtos.ExecutionSummary;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.domain.ExecutionStatus;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.execution.engine.WorkerHeartbeat;
import com.orchestrix.execution.engine.WorkerPool;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.identity.security.CurrentWorkspace;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operator views. Both endpoints need at least the OPERATOR role in the workspace. */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private final ExecutionService executions;
    private final TaskWorker worker;
    private final WorkerPool pool;
    private final JdbcTemplate jdbc;
    private final OrchestrixProperties properties;

    public AdminController(ExecutionService executions, TaskWorker worker, WorkerPool pool, JdbcTemplate jdbc,
                           OrchestrixProperties properties) {
        this.executions = executions;
        this.worker = worker;
        this.pool = pool;
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @GetMapping("/executions/failed")
    public List<ExecutionSummary> failed(@CurrentWorkspace(role = WorkspaceRole.OPERATOR) WorkspaceContext ws) {
        return executions.listByStatus(ws, List.of(ExecutionStatus.FAILED, ExecutionStatus.TIMED_OUT));
    }

    public record LeaseHolder(String workerId, long runningTasks) {
    }

    /** One worker process of the installation. alive = it wrote its heartbeat within the last 15 s, by the database clock. */
    public record WorkerNode(String workerId, int slots, Instant lastSeenAt, boolean alive) {
    }

    public record WorkerHealth(String localWorkerId, boolean localWorkerEnabled, Instant localLastPollAt,
                               long localTasksProcessed, long leaseDurationMs, Map<String, Long> workspaceTaskCounts,
                               long expiredLeases, List<LeaseHolder> leaseHolders, int localConcurrency,
                               int localBusySlots, List<WorkerNode> workers) {
    }

    /**
     * workers lists every worker process, whichever node answers. The local* fields describe only the
     * node that answers. Task counts and lease holders are scoped to the caller's workspace.
     */
    @GetMapping("/workers/health")
    public WorkerHealth health(@CurrentWorkspace(role = WorkspaceRole.OPERATOR) WorkspaceContext ws) {
        Map<String, Long> counts = new java.util.TreeMap<>();
        jdbc.query("""
                SELECT t.status, count(*) FROM task_executions t JOIN workflow_executions e ON e.id = t.execution_id
                WHERE e.workspace_id = ? AND t.status IN ('READY','RUNNING','RETRY_WAIT','WAITING_FOR_APPROVAL')
                GROUP BY t.status""",
                rs -> {
                    counts.put(rs.getString(1), rs.getLong(2));
                }, ws.workspaceId());
        Long expired = jdbc.queryForObject("""
                SELECT count(*) FROM task_executions t JOIN workflow_executions e ON e.id = t.execution_id
                WHERE e.workspace_id = ? AND t.status = 'RUNNING' AND t.lease_expires_at < now()""",
                Long.class, ws.workspaceId());
        List<LeaseHolder> holders = jdbc.query("""
                SELECT split_part(t.lease_owner, '#', 1) AS worker, count(*) FROM task_executions t JOIN workflow_executions e ON e.id = t.execution_id
                WHERE e.workspace_id = ? AND t.status = 'RUNNING' GROUP BY worker ORDER BY worker""",
                (rs, i) -> new LeaseHolder(rs.getString(1), rs.getLong(2)), ws.workspaceId());
        List<WorkerNode> workers = jdbc.query("""
                SELECT worker_id, slots, last_seen_at, last_seen_at > now() - make_interval(secs => ?) AS alive
                FROM worker_nodes ORDER BY alive DESC, worker_id""",
                (rs, i) -> new WorkerNode(rs.getString("worker_id"), rs.getInt("slots"),
                        rs.getTimestamp("last_seen_at").toInstant(), rs.getBoolean("alive")),
                WorkerHeartbeat.ALIVE_SECONDS);
        return new WorkerHealth(worker.workerId(), properties.worker().enabled(), worker.lastPollAt(),
                worker.processedCount(), properties.worker().leaseDurationMs(), counts,
                expired == null ? 0 : expired, holders, pool.concurrency(), pool.busySlots(), workers);
    }
}
