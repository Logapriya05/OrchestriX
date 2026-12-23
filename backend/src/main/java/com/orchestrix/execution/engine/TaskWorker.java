package com.orchestrix.execution.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.limits.WorkspaceRateLimits;
import com.orchestrix.common.observability.OrchestrixMetrics;
import com.orchestrix.common.observability.RunTracing;
import com.orchestrix.identity.WorkspaceAccessService;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolCredentials;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolException;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * PostgreSQL-backed worker: claim -> run handler (outside any transaction) -> report outcome.
 *
 * The handler runs with no transaction or DB lock held, so a slow tool cannot block the database.
 * If this process dies mid-task, nothing is lost: the task stays RUNNING until its lease expires
 * and LeaseRecoveryJob reschedules it (at-least-once execution, which is why tools declare
 * whether they are idempotent and receive an idempotency key).
 *
 * While a tool runs, the lease is renewed every third of its duration, so the lease can stay
 * short (fast crash recovery) without limiting how long a tool may take.
 */
@Component
public class TaskWorker {

    private static final Logger log = LoggerFactory.getLogger(TaskWorker.class);
    static final int MAX_OUTPUT_BYTES = 16 * 1024;

    private final TaskClaimer claimer;
    private final ExecutionEngine engine;
    private final ToolRegistry tools;
    private final WorkspaceAccessService access;
    private final ConcurrencyRetry retry;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final long leaseMs;
    private final String workerId;
    private final ExecutorService handlerExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicLong processed = new AtomicLong();
    private final AtomicReference<Instant> lastPollAt = new AtomicReference<>();
    private final OrchestrixMetrics metrics;
    private final WorkspaceRateLimits rateLimits;
    private final ToolCredentials credentials;
    private final RunTracing tracing;

    public TaskWorker(TaskClaimer claimer, ExecutionEngine engine, ToolRegistry tools, WorkspaceAccessService access,
                      ConcurrencyRetry retry, ObjectMapper mapper, Clock clock, OrchestrixProperties properties,
                      OrchestrixMetrics metrics, WorkspaceRateLimits rateLimits, ToolCredentials credentials,
                      RunTracing tracing) {
        this.credentials = credentials;
        this.tracing = tracing;
        this.rateLimits = rateLimits;
        this.claimer = claimer;
        this.engine = engine;
        this.tools = tools;
        this.access = access;
        this.retry = retry;
        this.mapper = mapper;
        this.clock = clock;
        this.leaseMs = properties.worker().leaseDurationMs();
        this.metrics = metrics;
        this.workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Claims and runs at most one task. Returns true if a task was processed. */
    public boolean runOnce() {
        Optional<ClaimedTask> claimed = claimNext(workerId);
        claimed.ifPresent(this::runClaimed);
        return claimed.isPresent();
    }

    /** Claims the next task under the given lease owner without running it (see WorkerPool). */
    Optional<ClaimedTask> claimNext(String leaseOwner) {
        lastPollAt.set(clock.instant());
        return retry.run("claim", () -> claimer.claimNext(leaseOwner, leaseMs));
    }

    void runClaimed(ClaimedTask task) {
        process(task, "poll");
    }

    /** Event path: dedupe the event and try to claim exactly this task. Returns true if this worker ran it. */
    public boolean runTaskForEvent(String consumer, long eventId, String eventType, Long taskId) {
        Optional<ClaimedTask> claimed = retry.run("claim",
                () -> claimer.claimForEvent(consumer, eventId, eventType, taskId, workerId + "#event", leaseMs));
        claimed.ifPresent(task -> process(task, "event"));
        return claimed.isPresent();
    }

    private void process(ClaimedTask task, String path) {
        // Every log line below, and in the engine calls, names the run and task it belongs to.
        MDC.put("executionId", String.valueOf(task.executionId()));
        MDC.put("taskId", String.valueOf(task.taskId()));
        MDC.put("taskKey", task.taskKey());
        MDC.put("attempt", String.valueOf(task.attempt()));
        MDC.put("worker", task.workerId());
        try {
            // The run's own trace, so a request and the tasks it caused show up together.
            tracing.inSpan(task.traceParent(), "task " + task.taskType(), span -> {
                span.tag("orchestrix.execution_id", task.executionId());
                span.tag("orchestrix.task_key", task.taskKey());
                span.tag("orchestrix.attempt", task.attempt());
                span.tag("orchestrix.worker", task.workerId());
                span.tag("orchestrix.outcome", runAndReport(task, path));
            });
        } finally {
            List.of("executionId", "taskId", "taskKey", "attempt", "worker").forEach(MDC::remove);
        }
    }

    /** Returns SUCCESS or the failure category. */
    private String runAndReport(ClaimedTask task, String path) {
        long started = System.nanoTime();
        TaskOutcome outcome = execute(task);
        String category = outcome instanceof TaskOutcome.Failure f ? f.category() : "SUCCESS";
        metrics.taskExecuted(task.taskType(), category, path,
                Duration.ofNanos(System.nanoTime() - started));
        if (outcome instanceof TaskOutcome.Failure failure) {
            log.info("Attempt failed: {} ({})", failure.category(), failure.retryable() ? "can be retried" : "final");
        }
        boolean applied = retry.run("complete", () -> engine.completeTask(task, outcome));
        if (!applied) {
            metrics.staleResultDiscarded();
        }
        processed.incrementAndGet();
        return category;
    }

    /** Drains up to maxTasks claimable tasks sequentially. */
    public int drain(int maxTasks) {
        int count = 0;
        while (count < maxTasks && runOnce()) {
            count++;
        }
        return count;
    }

    TaskOutcome execute(ClaimedTask task) {
        ToolHandler handler = tools.find(task.taskType()).orElse(null);
        if (handler == null) {
            return new TaskOutcome.Failure(false, "UNKNOWN_TOOL", "Tool '" + task.taskType() + "' is not registered");
        }
        ToolDefinition definition = handler.definition();
        // Authorize on every execution, not only at publish time: the requester may have lost access since.
        Optional<WorkspaceRole> role = access.currentRole(task.requestedBy(), task.workspaceId());
        if (role.isEmpty() || !role.get().atLeast(definition.requiredRole())) {
            return new TaskOutcome.Failure(false, "NOT_AUTHORIZED",
                    "Requester no longer has permission to run '" + definition.name() + "'");
        }
        var paramErrors = handler.validateParams(task.params());
        if (!paramErrors.isEmpty()) {
            return new TaskOutcome.Failure(false, "INVALID_INPUT", String.join("; ", paramErrors));
        }
        long waitMs = rateLimits.toolCall(task.workspaceId(), definition.name(), definition.rateLimitPerMinute());
        if (waitMs > 0) {
            return new TaskOutcome.Failure(true, "RATE_LIMITED", "This workspace may use '" + definition.name() + "' "
                    + definition.rateLimitPerMinute() + " times per minute", Duration.ofMillis(waitMs));
        }
        ToolContext context = new ToolContext(task.taskId(), task.executionId() + ":" + task.taskKey(),
                task.attempt(), task.params(), task.upstreamOutputs(), credentials.of(definition.name()));
        Future<Map<String, Object>> future = handlerExecutor.submit(tracing.wrap(() -> handler.execute(context)));
        try {
            Map<String, Object> output = awaitWithHeartbeat(future, definition.timeout(), task);
            if (output == null) {
                future.cancel(true);
                // Another worker owns the task now; completeTask will discard this outcome as stale.
                return new TaskOutcome.Failure(true, "LEASE_LOST", "Lease was taken over while the tool was running");
            }
            List<String> outputErrors = definition.outputErrors(output);
            if (!outputErrors.isEmpty()) {
                return new TaskOutcome.Failure(false, "INVALID_OUTPUT", "Tool output: " + String.join("; ", outputErrors));
            }
            byte[] json = mapper.writeValueAsBytes(output);
            if (json.length > MAX_OUTPUT_BYTES) {
                return new TaskOutcome.Failure(false, "OUTPUT_TOO_LARGE", "Tool output exceeds " + MAX_OUTPUT_BYTES + " bytes");
            }
            return new TaskOutcome.Success(new String(json, java.nio.charset.StandardCharsets.UTF_8),
                    definition.auditOfResult(output));
        } catch (TimeoutException e) {
            future.cancel(true);
            // Ambiguous: the tool may or may not have had its effect. Retrying is only safe for idempotent tools.
            return new TaskOutcome.Failure(definition.idempotent(), "TIMEOUT",
                    "Tool did not finish within " + definition.timeout().toMillis() + " ms");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ToolException toolError) {
                return new TaskOutcome.Failure(toolError.isRetryable(), toolError.getCategory(), toolError.getMessage());
            }
            log.error("Tool {} crashed on task {}", definition.name(), task.taskId(), e.getCause());
            // Ambiguous like a timeout: the tool may have crashed after its effect.
            return new TaskOutcome.Failure(definition.idempotent(), "HANDLER_ERROR", "Unexpected tool error");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new TaskOutcome.Failure(definition.idempotent(), "INTERRUPTED", "Worker was interrupted");
        } catch (JsonProcessingException e) {
            return new TaskOutcome.Failure(false, "INVALID_OUTPUT", "Tool output is not serializable");
        }
    }

    /**
     * Waits for the tool in steps of a third of the lease and renews the lease after each step.
     * Returns null if the lease was lost, and throws TimeoutException at the tool's own timeout.
     */
    private Map<String, Object> awaitWithHeartbeat(Future<Map<String, Object>> future, Duration timeout, ClaimedTask task)
            throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + timeout.toNanos();
        long heartbeat = TimeUnit.MILLISECONDS.toNanos(Math.max(1, leaseMs / 3));
        while (true) {
            long remaining = deadline - System.nanoTime();
            try {
                Map<String, Object> output = future.get(Math.max(0, Math.min(remaining, heartbeat)), TimeUnit.NANOSECONDS);
                return output == null ? Map.of() : output;
            } catch (TimeoutException e) {
                if (deadline - System.nanoTime() <= 0) {
                    throw e;
                }
                if (!renewLease(task)) {
                    log.warn("Lost the lease of task {} attempt {}; stopping the tool", task.taskId(), task.attempt());
                    return null;
                }
            }
        }
    }

    private boolean renewLease(ClaimedTask task) {
        try {
            return claimer.renewLease(task, leaseMs);
        } catch (RuntimeException e) {
            // A database hiccup is not a lost lease: keep running, the next heartbeat tries again.
            log.warn("Could not renew the lease of task {}", task.taskId(), e);
            return true;
        }
    }

    public String workerId() {
        return workerId;
    }

    public long processedCount() {
        return processed.get();
    }

    public Instant lastPollAt() {
        return lastPollAt.get();
    }

    @PreDestroy
    void shutdown() {
        handlerExecutor.shutdownNow();
    }
}
