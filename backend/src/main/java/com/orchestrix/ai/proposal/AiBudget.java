package com.orchestrix.ai.proposal;

import com.orchestrix.ai.gateway.AiCompletion;
import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.gateway.AiPrompt;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The daily AI budget of a workspace (ADR-048). A call is reserved at its highest price before it starts and
 * settled at its real cost afterwards. The {@code ai_requests} row is the reservation, so one SUM counts both
 * finished and running calls. If the server stops in between, the row stays PENDING at the highest price and
 * counts until the UTC day ends: nobody knows whether the provider billed that call.
 */
@Component
public class AiBudget {

    private final AiRequestLogRepository aiRequests;
    private final WorkspaceRepository workspaces;
    private final AiGateway gateway;
    private final Clock clock;
    private final BigDecimal dailyBudget;
    private final Duration timeout;

    public AiBudget(AiRequestLogRepository aiRequests, WorkspaceRepository workspaces, AiGateway gateway, Clock clock,
                    OrchestrixProperties properties) {
        this.aiRequests = aiRequests;
        this.workspaces = workspaces;
        this.gateway = gateway;
        this.clock = clock;
        this.dailyBudget = properties.ai().dailyBudgetUsd();
        this.timeout = Duration.ofMillis(properties.ai().timeoutMs());
    }

    /**
     * Commits before the model is called, so the workspace lock is held only for these few statements.
     *
     * @return the id of the reservation, to be settled once
     * @throws ApiException 429 if the call does not fit into what is left of today's budget
     */
    @Transactional
    public Long reserve(WorkspaceContext ctx, AiPrompt prompt) {
        BigDecimal highestCost = gateway.maxCostUsd(prompt);
        boolean limited = dailyBudget.signum() > 0;
        if (limited) {
            // Requests of one workspace take turns here. Without this lock two of them could read the same sum.
            workspaces.lockById(ctx.workspaceId()).orElseThrow();
        }
        Instant now = clock.instant(); // after the wait for the lock, which may have crossed midnight
        if (limited) {
            refuseIfItDoesNotFit(ctx.workspaceId(), highestCost, now);
        }
        return aiRequests.save(AiRequestLog.reservation(ctx.workspaceId(), ctx.userId(), gateway.providerName(),
                gateway.modelName(), prompt.promptVersion(), highestCost, now)).getId();
    }

    private void refuseIfItDoesNotFit(long workspaceId, BigDecimal highestCost, Instant now) {
        Instant today = now.truncatedTo(ChronoUnit.DAYS);
        BigDecimal counted = aiRequests.costSince(workspaceId, today);
        if (fits(counted, highestCost)) {
            return;
        }
        // An older PENDING row belongs to a call that nobody waits for any more; it will not free anything today.
        Instant stillRunning = now.minus(timeout);
        BigDecimal running = aiRequests.pendingCostSince(workspaceId, stillRunning.isAfter(today) ? stillRunning : today);
        if (fits(counted.subtract(running), highestCost)) {
            throw ApiException.tooManyRequests("Other AI calls of this workspace are still running and hold the rest of "
                    + "today's AI budget; try again shortly").retryAfter(timeout.toSeconds() + 1);
        }
        throw ApiException.tooManyRequests("This workspace has used its AI budget for today; it resets at 00:00 UTC")
                .retryAfter(Duration.between(now, today.plus(1, ChronoUnit.DAYS)).toSeconds() + 1);
    }

    /** The first condition matters for calls that cost nothing: a used-up budget refuses those as well. */
    private boolean fits(BigDecimal counted, BigDecimal highestCost) {
        return counted.compareTo(dailyBudget) < 0 && counted.add(highestCost).compareTo(dailyBudget) <= 0;
    }

    /** Replaces the reserved price with the final one. In a transaction of its own: the money is spent, whatever happens to the proposal. */
    @Transactional
    public AiRequestLog settle(Long reservationId, AiCompletion completion, String errorCategory, BigDecimal cost, long latencyMs) {
        AiRequestLog call = aiRequests.lockById(reservationId).orElseThrow();
        call.settle(completion, errorCategory, cost, latencyMs);
        return call;
    }
}
