package com.orchestrix.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orchestrix.tool.handlers.ArithmeticTool;
import com.orchestrix.tool.handlers.MockHttpTool;
import com.orchestrix.tool.handlers.MockNotifyTool;
import com.orchestrix.tool.handlers.TextTransformTool;
import com.orchestrix.tool.handlers.WaitTool;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolHandlersTest {

    private static ToolContext ctx(Map<String, Object> params, int attempt, Map<String, Map<String, Object>> upstream) {
        return new ToolContext(1L, "1:t", attempt, params, upstream, Map.of());
    }

    @Test
    void textTransformUsesUpstreamResultWhenInputFromIsSet() throws Exception {
        TextTransformTool tool = new TextTransformTool();
        Map<String, Object> out = tool.execute(ctx(Map.of("operation", "UPPERCASE", "inputFrom", "fetch"), 1,
                Map.of("fetch", Map.of("result", "hello world"))));
        assertThat(out).containsEntry("result", "HELLO WORLD");
        assertThat(tool.execute(ctx(Map.of("operation", "WORD_COUNT", "text", " a b  c "), 1, Map.of())))
                .containsEntry("result", 3);
    }

    @Test
    void arithmeticIsExactAndRejectsDivisionByZeroPermanently() throws Exception {
        ArithmeticTool tool = new ArithmeticTool();
        assertThat(tool.execute(ctx(Map.of("operation", "ADD", "operands", List.of(0.1, 0.2)), 1, Map.of())))
                .containsEntry("result", "0.3");
        assertThatThrownBy(() -> tool.execute(ctx(Map.of("operation", "DIVIDE", "operands", List.of(1, 0)), 1, Map.of())))
                .isInstanceOfSatisfying(ToolException.class, e -> assertThat(e.isRetryable()).isFalse());
        assertThat(tool.validateParams(Map.of("operation", "ADD", "operands", List.of("1; DROP TABLE"))))
                .isNotEmpty();
    }

    @Test
    void mockHttpAcceptsOnlyNamedEndpointsAndSimulatesTransientFailures() throws Exception {
        MockHttpTool tool = new MockHttpTool();
        assertThat(tool.validateParams(Map.of("endpoint", "http://169.254.169.254/latest/meta-data"))).isNotEmpty();
        assertThatThrownBy(() -> tool.execute(ctx(Map.of("endpoint", "flaky"), 2, Map.of())))
                .isInstanceOfSatisfying(ToolException.class, e -> assertThat(e.isRetryable()).isTrue());
        assertThat(tool.execute(ctx(Map.of("endpoint", "flaky"), 3, Map.of()))).containsKey("result");
        assertThat(tool.execute(ctx(Map.of("endpoint", "weather", "city", "Pune"), 1, Map.of())))
                .isEqualTo(tool.execute(ctx(Map.of("endpoint", "weather", "city", "Pune"), 1, Map.of())));
    }

    @Test
    void notifyAlwaysRequiresApprovalAndOnlySimulates() throws Exception {
        MockNotifyTool tool = new MockNotifyTool();
        assertThat(tool.definition().requiresApproval()).isTrue();
        assertThat(tool.execute(ctx(Map.of("channel", "EMAIL", "message", "hi"), 1, Map.of())))
                .containsEntry("simulated", true).containsEntry("idempotencyKey", "1:t");
    }

    @Test
    void waitToolOnlyAcceptsAFewSecondsAndPassesItsInputOn() throws Exception {
        WaitTool tool = new WaitTool();
        assertThat(tool.validateParams(Map.of("seconds", 3, "text", "x"))).isEmpty();
        assertThat(tool.validateParams(Map.of("seconds", 6, "text", "x"))).isNotEmpty();
        assertThat(tool.validateParams(Map.of("seconds", "3", "text", "x"))).isNotEmpty();
        assertThat(tool.validateParams(Map.of("text", "x"))).isNotEmpty();
        assertThat(tool.execute(ctx(Map.of("seconds", 1, "inputFrom", "fetch"), 1,
                Map.of("fetch", Map.of("result", "hello"))))).containsEntry("result", "hello");
    }
}
