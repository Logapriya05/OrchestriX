package com.orchestrix.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.ai.gateway.AiCompletion;
import com.orchestrix.ai.gateway.AiGateway;
import com.orchestrix.ai.proposal.ProposalDtos.ProposalDto;
import com.orchestrix.ai.proposal.ProposalService;
import com.orchestrix.execution.ExecutionDtos.ExecutionDto;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.execution.engine.TaskWorker;
import com.orchestrix.workflow.WorkflowService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Text that is shortened before it is saved, with an emoji exactly where it is cut. Java stores an emoji as two
 * chars. PostgreSQL refuses half of one in a jsonb column, and a text column gets a question mark instead.
 */
class EmojiAtTextLimitIT extends IntegrationTestBase {

    private static final String EMOJI = "😀";

    @MockitoSpyBean AiGateway gateway;
    @Autowired ProposalService proposals;
    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskWorker worker;
    @Autowired ObjectMapper mapper;

    private long run(Object... tasks) {
        JsonNode definition = mapper.valueToTree(Map.of("schemaVersion", 1, "tasks", List.of(tasks)));
        long id = workflows.create(ADMIN, "emoji", null, definition).id();
        workflows.publish(ADMIN, id, null);
        return executions.start(ADMIN, id, null).executionId();
    }

    private static Map<String, Object> text(String text) {
        return Map.of("id", "text", "type", "text.transform", "params", Map.of("operation", "TRIM", "text", text));
    }

    private TaskDto task(ExecutionDto run, String key) {
        return run.tasks().stream().filter(t -> t.taskKey().equals(key)).findFirst().orElseThrow();
    }

    @ParameterizedTest(name = "{0} characters before the emoji")
    @CsvSource({"498, true", "499, false", "500, false"})
    void aLongNotificationIsRecordedWithoutHalfAnEmoji(int before, boolean emojiFits) {
        String start = "x".repeat(before);
        long id = run(text(start + EMOJI + "y".repeat(100)), Map.of("id", "send", "type", "notify.mock",
                "params", Map.of("channel", "SLACK", "inputFrom", "text"), "dependsOn", List.of("text")));
        worker.drain(5);
        executions.decide(MEMBER, executions.get(ADMIN, id).approvals().get(0).id(), true, null);

        worker.drain(5);

        ExecutionDto run = executions.get(ADMIN, id);
        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(task(run, "send").output().path("preview").asText()).isEqualTo(emojiFits ? start + EMOJI : start);
    }

    @Test
    void aLongErrorMessageIsSavedWithoutHalfAnEmoji() {
        String input = "x".repeat(1000 - "Not a number: ".length() - 1) + EMOJI + "y";
        long id = run(text(input), Map.of("id", "sum", "type", "math.arithmetic",
                "params", Map.of("operation", "ADD", "operands", List.of(1), "inputFrom", "text"), "dependsOn", List.of("text")));

        worker.drain(5);

        assertThat(task(executions.get(ADMIN, id), "sum").errorMessage())
                .isEqualTo("Not a number: " + input.substring(0, input.indexOf(EMOJI)));
    }

    @Test
    void aLongFailureReasonIsSavedWithoutHalfAnEmoji() {
        String prefix = "Task 'sum' failed: Not a number: ";
        String input = "x".repeat(1000 - prefix.length() - 1) + EMOJI + "y";
        long id = run(text(input), Map.of("id", "sum", "type", "math.arithmetic",
                "params", Map.of("operation", "ADD", "operands", List.of(1), "inputFrom", "text"), "dependsOn", List.of("text")));

        worker.drain(5);

        assertThat(executions.get(ADMIN, id).failureReason())
                .isEqualTo(prefix + input.substring(0, input.indexOf(EMOJI)));
    }

    @Test
    void aLongNameFromTheModelIsSavedWithoutHalfAnEmoji() throws Exception {
        String name = "n".repeat(119);
        String answer = mapper.writeValueAsString(Map.of("name", name + EMOJI,
                "workflow", Map.of("schemaVersion", 1, "tasks", List.of(text("hi")))));
        doReturn(new AiCompletion(answer, 1, 1, "test-model", BigDecimal.ZERO)).when(gateway).complete(any());

        ProposalDto created = proposals.create(ADMIN, "trim a text");

        assertThat(proposals.get(ADMIN, created.id()).suggestedName()).isEqualTo(name);
    }

    @Test
    void aLongGoalIsShortenedByTheBuiltInModelWithoutHalfAnEmoji() {
        String start = "notify the team ";
        String kept = start + "x".repeat(199 - start.length());

        ProposalDto created = proposals.create(ADMIN, kept + EMOJI + "y");

        assertThat(created.status()).isEqualTo("PENDING_REVIEW");
        assertThat(proposals.get(ADMIN, created.id()).workflow().at("/tasks/0/params/message").asText()).isEqualTo(kept);
    }
}
