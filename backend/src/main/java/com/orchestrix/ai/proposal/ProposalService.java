package com.orchestrix.ai.proposal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.ai.gateway.AiCompletion;
import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.gateway.AiPrompt;
import com.orchestrix.ai.gateway.AiProviderException;
import com.orchestrix.ai.gateway.PromptTemplates;
import com.orchestrix.ai.proposal.ProposalDtos.AiCallDto;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.api.NulCharacters;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.workflow.WorkflowService;
import com.orchestrix.workflow.domain.WorkflowDefinition;
import com.orchestrix.workflow.spec.ValidationError;
import com.orchestrix.workflow.spec.WorkflowSpec;
import com.orchestrix.workflow.spec.WorkflowSpecParser;
import com.orchestrix.workflow.spec.WorkflowSpecParser.WorkflowSpecParseException;
import com.orchestrix.workflow.spec.WorkflowValidator;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Natural-language goal -> AI proposal -> human review. The model's output is treated as
 * untrusted input: it is parsed strictly and run through the same WorkflowValidator (allowlist,
 * parameter schemas, DAG rules, role permissions) as a hand-written workflow. Accepting a proposal
 * only creates a DRAFT workflow; the AI never publishes or executes anything.
 */
@Service
public class ProposalService {

    private static final int MAX_OUTPUT_CHARS = 32_000;

    private final AiGateway gateway;
    private final PromptTemplates prompts;
    private final WorkflowSpecParser parser;
    private final WorkflowValidator validator;
    private final WorkflowService workflows;
    private final WorkflowProposalRepository proposals;
    private final AiRequestLogRepository aiRequests;
    private final EventRecorder events;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final long timeoutMs;
    private final BigDecimal dailyBudget;
    private final TransactionTemplate transactions;
    private final AiRateLimiter rateLimiter;
    private final CircuitBreaker breaker;
    private final OrchestrixMetrics metrics;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ProposalService(AiGateway gateway, PromptTemplates prompts, WorkflowSpecParser parser,
                           WorkflowValidator validator, WorkflowService workflows, WorkflowProposalRepository proposals,
                           AiRequestLogRepository aiRequests, EventRecorder events, ObjectMapper mapper, Clock clock,
                           OrchestrixProperties properties, PlatformTransactionManager transactionManager,
                           AiRateLimiter rateLimiter, AiCircuitBreaker aiCircuitBreaker, OrchestrixMetrics metrics) {
        this.gateway = gateway;
        this.prompts = prompts;
        this.parser = parser;
        this.validator = validator;
        this.workflows = workflows;
        this.proposals = proposals;
        this.aiRequests = aiRequests;
        this.events = events;
        this.mapper = mapper;
        this.clock = clock;
        this.timeoutMs = properties.ai().timeoutMs();
        this.dailyBudget = properties.ai().dailyBudgetUsd();
        this.transactions = new TransactionTemplate(transactionManager);
        this.rateLimiter = rateLimiter;
        this.breaker = aiCircuitBreaker.get();
        this.metrics = metrics;
    }

    /**
     * Not @Transactional on purpose: the model call can take seconds and must not hold a DB
     * connection. Two short transactions follow: first the call and its cost, then the proposal.
     */
    public ProposalDto create(WorkspaceContext ctx, String goal) {
        if (!rateLimiter.tryAcquire(ctx.workspaceId())) {
            throw ApiException.tooManyRequests("AI proposal limit for this workspace reached; try again in a minute").retryAfter(60);
        }
        Instant today = clock.instant().truncatedTo(ChronoUnit.DAYS);
        if (dailyBudget.signum() > 0 && aiRequests.costSince(ctx.workspaceId(), today).compareTo(dailyBudget) >= 0) {
            throw ApiException.tooManyRequests("This workspace has used its AI budget for today; it resets at 00:00 UTC")
                    .retryAfter(Duration.between(clock.instant(), today.plus(1, ChronoUnit.DAYS)).toSeconds() + 1);
        }
        AiPrompt prompt = prompts.workflowProposal(goal.strip());
        long started = System.nanoTime();
        AiCompletion completion = null;
        String errorCategory = null;
        if (!breaker.tryAcquirePermission()) {
            // Provider has been failing: fail fast instead of making every user wait for the timeout.
            errorCategory = "CIRCUIT_OPEN";
        } else {
            Future<AiCompletion> future = executor.submit(() -> gateway.complete(prompt));
            try {
                completion = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true); // nobody will read the answer
                errorCategory = "TIMEOUT";
            } catch (ExecutionException e) {
                errorCategory = e.getCause() instanceof AiProviderException ape ? ape.getCategory().name() : "PROVIDER_ERROR";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errorCategory = "PROVIDER_ERROR";
            }
            long elapsed = System.nanoTime() - started;
            if (completion != null) {
                breaker.onSuccess(elapsed, TimeUnit.NANOSECONDS);
            } else if (AiCircuitBreaker.countsAsProviderFailure(errorCategory)) {
                breaker.onError(elapsed, TimeUnit.NANOSECONDS, new AiProviderFailure(errorCategory));
            } else {
                breaker.releasePermission(); // e.g. a refusal: the provider is healthy
            }
        }
        long latencyMs = (System.nanoTime() - started) / 1_000_000;
        // A call that timed out may still be billed, so it counts against the budget at its highest price.
        BigDecimal cost = completion != null ? completion.estimatedCostUsd()
                : "TIMEOUT".equals(errorCategory) ? gateway.maxCostUsd(prompt) : BigDecimal.ZERO;
        metrics.aiCall(gateway.providerName(), completion == null ? errorCategory : "SUCCESS",
                java.time.Duration.ofMillis(latencyMs),
                completion == null ? null : completion.inputTokens(), completion == null ? null : completion.outputTokens(),
                cost);
        // Saved in a transaction of its own, before the answer is even read: the money is spent, so the daily
        // budget must count it even if the proposal cannot be saved.
        AiRequestLog call = aiRequests.save(new AiRequestLog(ctx.workspaceId(), ctx.userId(), gateway.providerName(),
                completion == null || completion.servedModel() == null ? gateway.modelName() : completion.servedModel(),
                prompt.promptVersion(),
                completion == null ? null : completion.inputTokens(),
                completion == null ? null : completion.outputTokens(),
                latencyMs, cost, errorCategory, clock.instant()));
        Outcome outcome = completion == null ? Outcome.failed(errorCategory) : interpret(ctx, completion.text());
        // Short transaction for the writes only (a self-call to a @Transactional method would bypass the proxy).
        return transactions.execute(status -> save(ctx, goal.strip(), prompt, call, outcome));
    }

    private ProposalDto save(WorkspaceContext ctx, String goal, AiPrompt prompt, AiRequestLog call, Outcome outcome) {
        WorkflowProposal proposal = proposals.save(new WorkflowProposal(ctx.workspaceId(), ctx.userId(), goal,
                outcome.name(), outcome.workflowJson(), outcome.status(),
                outcome.errors().isEmpty() ? null : toJson(outcome.errors()), outcome.errorCategory(),
                call.getId(), clock.instant()));
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "AI_PROPOSAL_CREATED", "PROPOSAL", proposal.getId(),
                null, Map.of("status", proposal.getStatus().name(), "model", gateway.modelName(),
                        "promptVersion", prompt.promptVersion()));
        return toDto(proposal, call);
    }

    /** Parses and validates raw model text. Never throws: every failure becomes a recorded outcome. */
    Outcome interpret(WorkspaceContext ctx, String text) {
        if (text == null || text.isBlank()) {
            return Outcome.failed("MALFORMED_OUTPUT");
        }
        if (text.length() > MAX_OUTPUT_CHARS) {
            return Outcome.failed("OUTPUT_TOO_LARGE");
        }
        JsonNode root;
        try {
            root = mapper.readTree(text);
        } catch (JsonProcessingException e) {
            return Outcome.failed("MALFORMED_OUTPUT");
        }
        if (root == null || !root.isObject() || !root.path("workflow").isObject()) {
            return Outcome.failed("MALFORMED_OUTPUT");
        }
        if (NulCharacters.find(root).isPresent()) {
            return Outcome.failed("MALFORMED_OUTPUT"); // the database could not store it
        }
        String name = root.path("name").isTextual() ? root.path("name").asText().strip() : "AI proposed workflow";
        name = name.isEmpty() ? "AI proposed workflow" : name.substring(0, Math.min(name.length(), 120));
        WorkflowSpec spec;
        try {
            spec = parser.parse(root.path("workflow"));
        } catch (WorkflowSpecParseException e) {
            return new Outcome(WorkflowProposal.Status.FAILED, name, null,
                    List.of(new ValidationError("workflow", "SCHEMA_MISMATCH", e.getMessage())), "SCHEMA_MISMATCH");
        }
        List<ValidationError> errors = validator.validateForRole(spec, ctx.role());
        return new Outcome(errors.isEmpty() ? WorkflowProposal.Status.PENDING_REVIEW : WorkflowProposal.Status.INVALID,
                name, parser.toJson(spec), errors, errors.isEmpty() ? null : "VALIDATION_FAILED");
    }

    record Outcome(WorkflowProposal.Status status, String name, String workflowJson, List<ValidationError> errors,
                   String errorCategory) {
        static Outcome failed(String category) {
            return new Outcome(WorkflowProposal.Status.FAILED, null, null, List.of(), category);
        }
    }

    @Transactional(readOnly = true)
    public ProposalDto get(WorkspaceContext ctx, Long id) {
        WorkflowProposal proposal = proposals.findByIdAndWorkspaceId(id, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Proposal " + id));
        return toDto(proposal, aiRequests.findById(proposal.getAiRequestId()).orElse(null));
    }

    @Transactional(readOnly = true)
    public List<ProposalDto> list(WorkspaceContext ctx) {
        return proposals.findByWorkspaceIdOrderByIdDesc(ctx.workspaceId(), PageRequest.of(0, 50)).stream()
                .map(p -> toDto(p, aiRequests.findById(p.getAiRequestId()).orElse(null))).toList();
    }

    @Transactional
    public ProposalDto accept(WorkspaceContext ctx, Long id, String nameOverride) {
        WorkflowProposal proposal = proposals.lockByIdAndWorkspaceId(id, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Proposal " + id));
        if (proposal.getStatus() != WorkflowProposal.Status.PENDING_REVIEW) {
            throw ApiException.conflict("Only a PENDING_REVIEW proposal can be accepted; this one is " + proposal.getStatus());
        }
        WorkflowSpec spec = parser.parse(proposal.getProposedJson());
        // Validate again with the accepting user's role: the reviewer may have fewer permissions.
        List<ValidationError> errors = validator.validateForRole(spec, ctx.role());
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("Proposal no longer passes validation", errors);
        }
        String name = nameOverride != null && !nameOverride.isBlank() ? nameOverride.strip() : proposal.getSuggestedName();
        WorkflowDefinition workflow = workflows.createDefinition(ctx, name, "Created from AI proposal #" + id, spec,
                "WORKFLOW_CREATED_FROM_PROPOSAL");
        proposal.accept(workflow.getId(), ctx.userId(), clock.instant());
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "AI_PROPOSAL_ACCEPTED", "PROPOSAL", id, null,
                Map.of("workflowId", workflow.getId()));
        return toDto(proposal, aiRequests.findById(proposal.getAiRequestId()).orElse(null));
    }

    @Transactional
    public ProposalDto reject(WorkspaceContext ctx, Long id, String comment) {
        WorkflowProposal proposal = proposals.lockByIdAndWorkspaceId(id, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Proposal " + id));
        if (proposal.getStatus() != WorkflowProposal.Status.PENDING_REVIEW
                && proposal.getStatus() != WorkflowProposal.Status.INVALID) {
            throw ApiException.conflict("Proposal is already " + proposal.getStatus());
        }
        proposal.reject(ctx.userId(), comment, clock.instant());
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), "AI_PROPOSAL_REJECTED", "PROPOSAL", id, null,
                comment == null ? Map.of() : Map.of("comment", comment));
        return toDto(proposal, aiRequests.findById(proposal.getAiRequestId()).orElse(null));
    }

    private ProposalDto toDto(WorkflowProposal p, AiRequestLog log) {
        AiCallDto call = log == null ? null : new AiCallDto(log.getProvider(), log.getModel(), log.getPromptVersion(),
                log.getInputTokens(), log.getOutputTokens(), log.getLatencyMs(), log.getEstimatedCost(),
                log.getStatus(), log.getErrorCategory());
        return new ProposalDto(p.getId(), p.getGoal(), p.getSuggestedName(), p.getStatus().name(),
                read(p.getProposedJson()), read(p.getValidationErrors()), p.getErrorCategory(),
                p.getAcceptedWorkflowId(), p.getRequestedBy(), p.getDecidedBy(), p.getDecidedAt(),
                p.getDecisionComment(), p.getCreatedAt(), call);
    }

    private JsonNode read(String json) {
        try {
            return json == null ? null : mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** Marker exception so the circuit breaker can record a categorized provider failure. */
    static final class AiProviderFailure extends RuntimeException {
        AiProviderFailure(String category) {
            super(category, null, false, false);
        }
    }
}
