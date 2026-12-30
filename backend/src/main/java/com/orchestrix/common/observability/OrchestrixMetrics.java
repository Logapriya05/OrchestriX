package com.orchestrix.common.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Application metrics, all prefixed "orchestrix.". Tags are low-cardinality on purpose (tool
 * name, outcome category, provider): never ids, goals or anything user-written.
 */
@Component
public class OrchestrixMetrics {

    /** WorkerHeartbeat.ALIVE_SECONDS */
    private static final String ALIVE = " WHERE last_seen_at > now() - INTERVAL '15 seconds'";

    private final MeterRegistry registry;
    private final Timer startDelay;

    public OrchestrixMetrics(MeterRegistry registry, JdbcTemplate jdbc) {
        this.registry = registry;
        Gauge.builder("orchestrix.outbox.backlog", jdbc,
                        db -> count(db, "SELECT count(*) FROM outbox_events WHERE published_at IS NULL AND failed_at IS NULL"))
                .description("Outbox events not yet published to Kafka").register(registry);
        Gauge.builder("orchestrix.tasks.ready", jdbc,
                        db -> count(db, "SELECT count(*) FROM task_executions WHERE status IN ('READY', 'RETRY_WAIT')"))
                .description("Tasks waiting for a worker").register(registry);
        Gauge.builder("orchestrix.tasks.running", jdbc,
                        db -> count(db, "SELECT count(*) FROM task_executions WHERE status = 'RUNNING'"))
                .description("Tasks currently leased by a worker").register(registry);
        Gauge.builder("orchestrix.workers.alive", jdbc, db -> count(db, "SELECT count(*) FROM worker_nodes" + ALIVE))
                .description("Worker processes seen in the last seconds, over all nodes").register(registry);
        Gauge.builder("orchestrix.workers.capacity", jdbc,
                        db -> count(db, "SELECT COALESCE(sum(slots), 0) FROM worker_nodes" + ALIVE))
                .description("Tasks all living workers can run at once").register(registry);
        // The 5 s bucket is the target in docs/operations-targets.md; the alert RunsStartLate reads it.
        startDelay = Timer.builder("orchestrix.execution.start.delay")
                .description("From the start request to the first worker, for steps that wait for nothing else")
                .serviceLevelObjectives(Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(5),
                        Duration.ofSeconds(30))
                .register(registry);
        // Start at 0: Prometheus cannot see an increase in a counter whose first value is already 1.
        List.of("orchestrix.lease.recovered", "orchestrix.outbox.set_aside", "orchestrix.events.dead_lettered")
                .forEach(name -> Counter.builder(name).register(registry));
        Counter.builder("orchestrix.schedules.fired").tag("outcome", "failed").register(registry);
        // http.server.requests gets a counter for status 503 only with the first 503. After a database outage its first
        // measured value can be 425, which looks like no change. This sum exists from the start.
        FunctionCounter.builder("orchestrix.http.server.errors", registry, OrchestrixMetrics::serverErrors)
                .description("Requests answered with a 5xx status").register(registry);
    }

    private static double serverErrors(MeterRegistry registry) {
        return registry.find("http.server.requests").tag("outcome", "SERVER_ERROR").timers().stream()
                .mapToLong(Timer::count).sum();
    }

    private static double count(JdbcTemplate jdbc, String sql) {
        try {
            Long n = jdbc.queryForObject(sql, Long.class);
            return n == null ? Double.NaN : n;
        } catch (RuntimeException e) {
            return Double.NaN; // database unavailable: report "no data", not zero
        }
    }

    public void workerSlots(Supplier<Number> busy, int total) {
        Gauge.builder("orchestrix.worker.slots.busy", busy).description("Tasks this node is running now").register(registry);
        Gauge.builder("orchestrix.worker.slots.total", () -> total).description("Tasks this node can run at once").register(registry);
    }

    /** One due cron schedule. outcome = started or failed. */
    public void scheduleFired(boolean started) {
        Counter.builder("orchestrix.schedules.fired").tag("outcome", started ? "started" : "failed")
                .register(registry).increment();
    }

    /** One tool run on a worker. outcome = SUCCESS or the failure category (TIMEOUT, NOT_AUTHORIZED, ...). */
    public void taskExecuted(String tool, String outcome, String path, Duration duration) {
        Timer.builder("orchestrix.task.duration")
                .description("Tool execution time per attempt")
                .tag("tool", tool).tag("outcome", outcome).tag("path", path)
                .register(registry).record(duration);
    }

    public void firstStepClaimed(Duration sinceRequest) {
        startDelay.record(sinceRequest.isNegative() ? Duration.ZERO : sinceRequest); // the two times come from two clocks
    }

    /** A worker's result was discarded because its lease had been taken over (fencing). */
    public void staleResultDiscarded() {
        Counter.builder("orchestrix.task.stale_results").register(registry).increment();
    }

    /** Kafka refused or did not answer; the event stays in the outbox and is tried again. */
    public void outboxSendFailed() {
        Counter.builder("orchestrix.outbox.send_failures").register(registry).increment();
    }

    /** An outbox event that can never be sent. Someone has to look at it. */
    public void outboxEventSetAside() {
        Counter.builder("orchestrix.outbox.set_aside").register(registry).increment();
    }

    /** Events published to Kafka that the task consumer has not handled yet; NaN while unknown. */
    public void consumerLag(Supplier<Number> lag) {
        Gauge.builder("orchestrix.events.consumer_lag", lag).register(registry);
    }

    /** A consumed event that went to the dead-letter topic. */
    public void eventDeadLettered() {
        Counter.builder("orchestrix.events.dead_lettered").register(registry).increment();
    }

    public void leasesRecovered(int count) {
        if (count > 0) {
            Counter.builder("orchestrix.lease.recovered").register(registry).increment(count);
        }
    }

    public void executionsTimedOut(int count) {
        if (count > 0) {
            Counter.builder("orchestrix.executions.timed_out").register(registry).increment(count);
        }
    }

    public void approvalsExpired(int count) {
        if (count > 0) {
            Counter.builder("orchestrix.approvals.expired").register(registry).increment(count);
        }
    }

    public void executionStarted(boolean created) {
        Counter.builder("orchestrix.executions.started").tag("deduplicated", String.valueOf(!created))
                .register(registry).increment();
    }

    public void aiCall(String provider, String status, Duration latency, Integer inputTokens, Integer outputTokens,
                       BigDecimal costUsd) {
        Timer.builder("orchestrix.ai.latency").tag("provider", provider).tag("status", status)
                .register(registry).record(latency);
        if (inputTokens != null) {
            Counter.builder("orchestrix.ai.tokens").tag("provider", provider).tag("direction", "input")
                    .register(registry).increment(inputTokens);
        }
        if (outputTokens != null) {
            Counter.builder("orchestrix.ai.tokens").tag("provider", provider).tag("direction", "output")
                    .register(registry).increment(outputTokens);
        }
        if (costUsd != null && costUsd.signum() > 0) {
            Counter.builder("orchestrix.ai.cost").baseUnit("usd").tag("provider", provider)
                    .register(registry).increment(costUsd.doubleValue());
        }
    }
}
