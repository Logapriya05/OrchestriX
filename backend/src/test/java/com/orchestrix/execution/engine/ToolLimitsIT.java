package com.orchestrix.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.execution.ExecutionDtos.AttemptDto;
import com.orchestrix.execution.ExecutionDtos.TaskDto;
import com.orchestrix.execution.ExecutionService;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.it.IntegrationTestBase;
import com.orchestrix.tool.ToolAudit;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolException;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolOutput;
import com.orchestrix.workflow.WorkflowService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;

/** What the worker does with a tool that is slow, crashes, returns bad output or is used too often. */
@TestPropertySource(properties = "orchestrix.tools.credentials.[test.with-key].token=secret-token")
class ToolLimitsIT extends IntegrationTestBase {

    @TestConfiguration
    static class Tools {
        @Bean ToolHandler slow() {
            return tool("test.slow", true, 0, ToolLimitsIT::sleepTooLong);
        }

        @Bean ToolHandler slowUnsafe() {
            return tool("test.slow-unsafe", false, 0, ToolLimitsIT::sleepTooLong);
        }

        @Bean ToolHandler crash() {
            return tool("test.crash", true, 0, context -> {
                throw new IllegalStateException("password=hunter2");
            });
        }

        @Bean ToolHandler crashUnsafe() {
            return tool("test.crash-unsafe", false, 0, context -> {
                throw new IllegalStateException("bug");
            });
        }

        @Bean ToolHandler huge() {
            return tool("test.huge", true, 0, context -> Map.of("result", "x".repeat(20_000)));
        }

        @Bean ToolHandler undeclared() {
            return tool("test.undeclared", true, 0, context -> Map.of("result", "ok", "internalToken", "abc"));
        }

        @Bean ToolHandler limited() {
            return tool("test.limited", true, 2, context -> Map.of("result", "ok"));
        }

        @Bean ToolHandler wrongType() {
            return tool("test.wrong-type", true, 0, context -> Map.of("result", List.of("private value")));
        }

        @Bean ToolHandler withKey() {
            return tool("test.with-key", true, 0, context -> Map.of("result", "sees " + context.credentials().keySet()));
        }

        @Bean ToolHandler withoutKey() {
            return tool("test.without-key", true, 0, context -> Map.of("result", "sees " + context.credentials().keySet()));
        }
    }

    private static Map<String, Object> sleepTooLong(ToolContext context) {
        try {
            Thread.sleep(5_000);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        return Map.of("result", "late");
    }

    private static ToolHandler tool(String name, boolean idempotent, int perMinute,
                                    Function<ToolContext, Map<String, Object>> body) {
        return new ToolHandler() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(name, 1, "Test tool", WorkspaceRole.MEMBER, false, Duration.ofMillis(300), idempotent,
                        perMinute, ToolOutput.result(ToolOutput.Type.TEXT, "The result"), Map.of(),
                        name.equals("test.with-key") ? Map.of("token", "TEST_TOKEN") : Map.of(), ToolAudit.NONE);
            }

            @Override
            public List<String> validateParams(Map<String, Object> params) {
                return List.of();
            }

            @Override
            public Map<String, Object> execute(ToolContext context) throws ToolException {
                return body.apply(context);
            }
        };
    }

    @Autowired WorkflowService workflows;
    @Autowired ExecutionService executions;
    @Autowired TaskWorker worker;
    @Autowired ObjectMapper mapper;

    private long start(String tool) throws Exception {
        long wf = workflows.create(ADMIN, tool, null, mapper.readTree(
                "{\"schemaVersion\":1,\"tasks\":[{\"id\":\"t\",\"type\":\"" + tool + "\",\"params\":{},\"maxAttempts\":2}]}")).id();
        workflows.publish(ADMIN, wf, null);
        return executions.start(ADMIN, wf, null).executionId();
    }

    private TaskDto runToTheEnd(String tool) throws Exception {
        long run = start(tool);
        worker.drain(5);
        return executions.get(ADMIN, run).tasks().get(0);
    }

    private static void assertFailed(TaskDto task, String category, int attempts) {
        assertThat(task.status()).isEqualTo("FAILED");
        assertThat(task.errorCategory()).isEqualTo(category);
        assertThat(task.attemptCount()).isEqualTo(attempts);
        assertThat(task.output()).isNull();
    }

    @Test
    void aTimeoutIsRetriedOnlyWhenTheToolIsSafeToRepeat() throws Exception {
        TaskDto safe = runToTheEnd("test.slow");
        assertFailed(safe, "TIMEOUT", 2);
        assertThat(safe.attempts()).extracting(AttemptDto::number).containsExactly(1, 2);
        assertThat(safe.attempts()).extracting(AttemptDto::outcome).containsExactly("RETRY_SCHEDULED", "FAILED");
        assertThat(safe.attempts()).allSatisfy(a -> {
            assertThat(a.errorCategory()).isEqualTo("TIMEOUT");
            assertThat(a.worker()).isNotBlank();
            assertThat(a.finishedAt()).isAfter(a.startedAt());
        });

        assertFailed(runToTheEnd("test.slow-unsafe"), "TIMEOUT", 1);
    }

    @Test
    void aCrashIsRetriedOnlyWhenTheToolIsSafeToRepeatAndItsMessageIsNotStored() throws Exception {
        TaskDto safe = runToTheEnd("test.crash");
        assertFailed(safe, "HANDLER_ERROR", 2);
        assertThat(safe.errorMessage()).doesNotContain("hunter2");
        assertFailed(runToTheEnd("test.crash-unsafe"), "HANDLER_ERROR", 1);
    }

    @Test
    void outputThatIsTooLargeOrNotDeclaredIsRejected() throws Exception {
        assertFailed(runToTheEnd("test.huge"), "OUTPUT_TOO_LARGE", 1);
        assertFailed(runToTheEnd("test.undeclared"), "INVALID_OUTPUT", 1);
        TaskDto wrongType = runToTheEnd("test.wrong-type");
        assertFailed(wrongType, "INVALID_OUTPUT", 1);
        assertThat(wrongType.errorMessage()).contains("'result' must be text").doesNotContain("private value");
    }

    @Test
    void aToolGetsOnlyTheCredentialsItDeclares() throws Exception {
        assertThat(runToTheEnd("test.with-key").output().path("result").asText()).isEqualTo("sees [token]");
        assertThat(runToTheEnd("test.without-key").output().path("result").asText()).isEqualTo("sees []");
    }

    @Test
    void aToolRemovedAfterPublishingIsNotRun() throws Exception {
        long run = start("test.huge");
        jdbc.update("UPDATE task_executions SET task_type = 'test.removed' WHERE execution_id = ?", run);
        worker.drain(5);
        assertFailed(executions.get(ADMIN, run).tasks().get(0), "UNKNOWN_TOOL", 1);
    }

    @Test
    void theThirdCallInAMinuteWaitsForItsTurn() throws Exception {
        start("test.limited");
        long workflow = jdbc.queryForObject("SELECT id FROM workflow_definitions", Long.class);
        executions.start(ADMIN, workflow, null);
        long third = executions.start(ADMIN, workflow, null).executionId();
        worker.drain(5);

        TaskDto waiting = executions.get(ADMIN, third).tasks().get(0);
        assertThat(waiting.status()).isEqualTo("RETRY_WAIT");
        assertThat(waiting.errorCategory()).isEqualTo("RATE_LIMITED");
        // Not the normal backoff (0 in tests): it waits until the first call is a minute old.
        assertThat(waiting.nextAttemptAt()).isAfter(Instant.now().plusSeconds(30));
    }
}
