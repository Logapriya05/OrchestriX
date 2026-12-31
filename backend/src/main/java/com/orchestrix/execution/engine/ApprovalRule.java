package com.orchestrix.execution.engine;

import com.orchestrix.execution.domain.WorkflowExecution;
import com.orchestrix.workflow.domain.WorkflowVersion;
import com.orchestrix.workflow.domain.WorkflowVersionRepository;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Who may not approve a run: everyone who decided what it does or that it runs (ADR-053). That is its starter, the author and
 * the publisher of its version, whoever last changed the schedule behind it, and everyone who retried it after somebody
 * else's rejection. Roles make no difference. Rejecting is open to every member, because it only stops work.
 */
@Component
public class ApprovalRule {

    enum Exclusion { SCHEDULE_CHANGED, REJECTION_OVERRULED }

    private final WorkflowVersionRepository versions;
    private final JdbcTemplate jdbc;

    ApprovalRule(WorkflowVersionRepository versions, JdbcTemplate jdbc) {
        this.versions = versions;
        this.jdbc = jdbc;
    }

    /** The reason this user may not approve the run, or empty when they may. */
    public Optional<String> refusal(WorkflowExecution execution, Long userId) {
        if (execution.getRequestedBy().equals(userId)) {
            return because("You started this run");
        }
        WorkflowVersion version = versions.findById(execution.getWorkflowVersionId()).orElseThrow();
        if (userId.equals(version.getCreatedBy())) {
            return because("You wrote this version of the workflow");
        }
        if (userId.equals(version.getPublishedBy())) {
            return because("You published this version of the workflow");
        }
        List<String> reasons = jdbc.queryForList(
                "SELECT reason FROM approval_exclusions WHERE execution_id = ? AND user_id = ?", String.class, execution.getId(), userId);
        // The column is written too, so that an older version of the application still finds it after a rollback.
        if (reasons.contains(Exclusion.REJECTION_OVERRULED.name()) || userId.equals(execution.getRejectionOverruledBy())) {
            return because("You retried this run after it was rejected");
        }
        return reasons.isEmpty() ? Optional.empty() : because("You changed the schedule that started this run");
    }

    void exclude(Long executionId, Long userId, Exclusion reason) {
        jdbc.update("INSERT INTO approval_exclusions (execution_id, user_id, reason) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                executionId, userId, reason.name());
    }

    private static Optional<String> because(String reason) {
        return Optional.of(reason + ", so another member has to approve it");
    }
}
