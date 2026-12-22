package com.orchestrix.execution.engine;

import com.orchestrix.common.observability.OrchestrixMetrics;
import com.orchestrix.execution.domain.ApprovalRequestRepository;
import com.orchestrix.execution.domain.ExecutionStatus;
import com.orchestrix.execution.domain.WorkflowExecutionRepository;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

/**
 * Finds approvals nobody answered in time and runs past their overall deadline, and hands each to
 * the engine in its own transaction. The engine re-checks under the execution lock, so several
 * nodes can run this job at once and a decision that commits first always wins.
 */
@Component
public class DeadlineJob {

    private static final Logger log = LoggerFactory.getLogger(DeadlineJob.class);
    private static final Pageable BATCH = PageRequest.of(0, 100);
    private static final Set<ExecutionStatus> OPEN = EnumSet.of(
            ExecutionStatus.PENDING, ExecutionStatus.RUNNING, ExecutionStatus.WAITING_FOR_APPROVAL);

    private final ApprovalRequestRepository approvals;
    private final WorkflowExecutionRepository executions;
    private final ExecutionEngine engine;
    private final ConcurrencyRetry retry;
    private final OrchestrixMetrics metrics;
    private final Clock clock;

    public DeadlineJob(ApprovalRequestRepository approvals, WorkflowExecutionRepository executions,
                       ExecutionEngine engine, ConcurrencyRetry retry, OrchestrixMetrics metrics, Clock clock) {
        this.approvals = approvals;
        this.executions = executions;
        this.engine = engine;
        this.retry = retry;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** How many approvals and runs this call actually changed. */
    public record Result(int approvalsExpired, int executionsTimedOut) {
    }

    public Result enforce() {
        // Approvals first: when both limits have passed, the run reports the more specific reason.
        int expired = apply("approval-expiry", approvals.findIdsPastExpiry(clock.instant(), BATCH), engine::expireApproval);
        metrics.approvalsExpired(expired);
        int timedOut = apply("execution-timeout", executions.findIdsPastDeadline(OPEN, clock.instant(), BATCH),
                engine::timeOutExecution);
        metrics.executionsTimedOut(timedOut);
        return new Result(expired, timedOut);
    }

    private int apply(String operation, List<Long> ids, Predicate<Long> action) {
        int changed = 0;
        for (Long id : ids) {
            try {
                if (retry.run(operation, () -> action.test(id))) {
                    changed++;
                }
            } catch (RuntimeException e) {
                log.error("{} failed for id {}", operation, id, e);
            }
        }
        return changed;
    }
}
