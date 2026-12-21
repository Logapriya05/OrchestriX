package com.orchestrix.workflow.spec;

import static org.assertj.core.api.Assertions.assertThat;

import com.orchestrix.TestTools;
import com.orchestrix.identity.domain.WorkspaceRole;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkflowValidatorTest {

    private final WorkflowValidator validator = new WorkflowValidator(TestTools.registry(), TestTools.mapper());

    private static TaskSpec text(String id, String... deps) {
        return new TaskSpec(id, "text.transform", Map.of("operation", "UPPERCASE", "text", "hi"), List.of(deps), null, null);
    }

    private static List<String> codes(List<ValidationError> errors) {
        return errors.stream().map(ValidationError::code).toList();
    }

    @Test
    void acceptsDiamondDag() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(text("a"), text("b", "a"), text("c", "a"), text("d", "b", "c")));
        assertThat(validator.validate(spec)).isEmpty();
    }

    @Test
    void rejectsCycle() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(text("a", "c"), text("b", "a"), text("c", "b"), text("free")));
        List<ValidationError> errors = validator.validate(spec);
        assertThat(codes(errors)).containsExactly("CYCLE");
        assertThat(errors.get(0).message()).contains("[a, b, c]").doesNotContain("free");
    }

    @Test
    void rejectsSelfDependencyAndUnknownDependency() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(text("a", "a"), text("b", "missing")));
        assertThat(codes(validator.validate(spec))).containsExactlyInAnyOrder("SELF_DEPENDENCY", "UNKNOWN_DEPENDENCY");
    }

    @Test
    void rejectsDuplicateAndMalformedIds() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(text("a"), text("a"), text("Bad Id")));
        assertThat(codes(validator.validate(spec))).containsExactlyInAnyOrder("DUPLICATE_TASK_ID", "INVALID_TASK_ID");
    }

    @Test
    void rejectsUnknownToolSuchAsShell() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(
                new TaskSpec("run", "shell.exec", Map.of("command", "rm -rf /"), null, null, null)));
        assertThat(codes(validator.validate(spec))).containsExactly("UNKNOWN_TASK_TYPE");
    }

    @Test
    void rejectsBadParametersFromToolSchema() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(
                new TaskSpec("t", "text.transform", Map.of("operation", "EXPLODE", "url", "http://x"), null, null, null),
                new TaskSpec("h", "http.mock", Map.of("endpoint", "https://evil.example"), null, null, null)));
        List<ValidationError> errors = validator.validate(spec);
        assertThat(codes(errors)).allMatch("INVALID_PARAMETER"::equals);
        assertThat(errors).extracting(ValidationError::message)
                .anyMatch(m -> m.contains("unknown parameter 'url'"))
                .anyMatch(m -> m.contains("'endpoint' must be one of"));
    }

    @Test
    void inputFromMustBeADirectDependency() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(text("a"),
                new TaskSpec("b", "text.transform", Map.of("operation", "TRIM", "inputFrom", "a"), null, null, null)));
        assertThat(codes(validator.validate(spec))).containsExactly("INPUT_NOT_A_DEPENDENCY");
    }

    @Test
    void enforcesTaskCountDepthAndAttemptLimits() {
        List<TaskSpec> many = new ArrayList<>();
        for (int i = 0; i <= WorkflowValidator.MAX_TASKS; i++) {
            many.add(text("t" + i));
        }
        assertThat(codes(validator.validate(new WorkflowSpec(1, many)))).containsExactly("TOO_MANY_TASKS");

        List<TaskSpec> chain = new ArrayList<>();
        chain.add(text("t0"));
        for (int i = 1; i <= WorkflowValidator.MAX_DEPTH; i++) {
            chain.add(text("t" + i, "t" + (i - 1)));
        }
        assertThat(codes(validator.validate(new WorkflowSpec(1, chain)))).containsExactly("TOO_DEEP");

        WorkflowSpec attempts = new WorkflowSpec(1, List.of(
                new TaskSpec("a", "text.transform", Map.of("operation", "TRIM", "text", "x"), null, null, 9)));
        assertThat(codes(validator.validate(attempts))).containsExactly("INVALID_MAX_ATTEMPTS");
    }

    @Test
    void rejectsEmptyWorkflowAndWrongSchemaVersion() {
        assertThat(codes(validator.validate(new WorkflowSpec(2, List.of()))))
                .containsExactly("UNSUPPORTED_SCHEMA_VERSION", "NO_TASKS");
    }

    @Test
    void approvalComesFromTaskFlagOrToolPolicy() {
        TaskSpec notify = new TaskSpec("n", "notify.mock", Map.of("channel", "SLACK", "message", "hi"), null, null, null);
        TaskSpec flagged = new TaskSpec("t", "text.transform", Map.of("operation", "TRIM", "text", "x"), null, true, null);
        assertThat(validator.requiresApproval(notify)).isTrue();
        assertThat(validator.requiresApproval(flagged)).isTrue();
        assertThat(validator.requiresApproval(text("plain"))).isFalse();
    }

    @Test
    void validateForRoleAddsNoErrorsForMembersOnMemberTools() {
        WorkflowSpec spec = new WorkflowSpec(1, List.of(text("a")));
        assertThat(validator.validateForRole(spec, WorkspaceRole.MEMBER)).isEmpty();
    }
}
