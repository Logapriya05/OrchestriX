package com.orchestrix.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orchestrix.tool.handlers.ArithmeticTool;
import com.orchestrix.tool.handlers.MockHttpTool;
import com.orchestrix.tool.handlers.MockNotifyTool;
import com.orchestrix.tool.handlers.TextTransformTool;
import com.orchestrix.tool.handlers.WaitTool;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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

    private static Object calculate(String operation, Object... operands) throws ToolException {
        return new ArithmeticTool().execute(ctx(Map.of("operation", operation, "operands", List.of(operands)), 1, Map.of()))
                .get("result");
    }

    /** The first number is text from an earlier task, as inputFrom delivers it. */
    private static Object calculateFrom(String upstream, String operation, Object operand) throws ToolException {
        return new ArithmeticTool().execute(ctx(Map.of("operation", operation, "operands", List.of(operand), "inputFrom", "t"),
                1, Map.of("t", Map.of("result", upstream)))).get("result");
    }

    private static void assertInvalidInput(ThrowingCallable calculation) {
        assertThatThrownBy(calculation).isInstanceOfSatisfying(ToolException.class, e -> {
            assertThat(e.isRetryable()).isFalse();
            assertThat(e.getCategory()).isEqualTo("INVALID_INPUT");
        });
    }

    // Boundary inputs are multiplied by 1: adding 0 to 1E+1000 would give a result of 1,001 digits.

    @Test
    void arithmeticAcceptsValuesAtPrecisionLimit() throws Exception {
        String digits = "9".repeat(1000);
        assertThat(calculate("MULTIPLY", new BigDecimal(digits), 1)).isEqualTo(digits);
        assertThat(calculateFrom("-" + digits, "MULTIPLY", 1)).isEqualTo("-" + digits);
    }

    @Test
    void arithmeticRejectsValuesAbovePrecisionLimit() {
        assertInvalidInput(() -> calculate("MULTIPLY", new BigDecimal("9".repeat(1001)), 1));
        ThrowingCallable fromEarlierTask = () -> calculateFrom("9".repeat(1001), "ADD", 1);
        assertInvalidInput(fromEarlierTask);
        assertThatThrownBy(fromEarlierTask).hasMessage("Numeric value exceeds supported limits "
                + "(maximum precision: 1000 digits; scale: -1000 to 1000)");
    }

    @Test
    void arithmeticAcceptsValuesAtScaleBoundaries() throws Exception {
        assertThat(calculate("MULTIPLY", new BigDecimal("1E+1000"), 1)).isEqualTo("1" + "0".repeat(1000));
        assertThat(calculate("MULTIPLY", new BigDecimal("1E-1000"), 1)).isEqualTo("0." + "0".repeat(999) + "1");
    }

    @Test
    void arithmeticRejectsValuesOutsideScaleBoundaries() {
        assertInvalidInput(() -> calculate("MULTIPLY", new BigDecimal("1E+1001"), 1));
        assertInvalidInput(() -> calculate("MULTIPLY", new BigDecimal("1E-1001"), 1));
    }

    /** Math.abs(Integer.MIN_VALUE) is negative, so a check written with it would let this value through. */
    @Test
    void arithmeticRejectsIntegerMinValueScale() {
        assertInvalidInput(() -> calculate("MULTIPLY", new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE), 1));
    }

    /** Few characters, millions of digits. Without the limits these keep a CPU busy long after the tool's timeout. */
    @Test
    @Timeout(10)
    void arithmeticRejectsHugeExponentsFromAnEarlierTask() {
        for (String huge : List.of("1E9999999", "1E-9999999", "1E40000000", "1E-40000000", "1E2147483648", "1E99999999999")) {
            for (String operation : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE")) {
                assertInvalidInput(() -> calculateFrom(huge, operation, 1));
            }
        }
        assertInvalidInput(() -> calculate("ADD", 1, new BigDecimal("1E40000000")));
    }

    @Test
    void arithmeticRejectsResultsThatGrowBeyondTheLimits() {
        BigDecimal large = new BigDecimal("1E+1000");
        BigDecimal small = new BigDecimal("1E-1000");
        assertInvalidInput(() -> calculate("ADD", large, small));
        assertInvalidInput(() -> calculate("SUBTRACT", large, small));
        assertInvalidInput(() -> calculate("MULTIPLY", large, large));
        assertInvalidInput(() -> calculate("DIVIDE", large, small));
        // The final result would be 1E+600 again: every step is checked, not only the last one.
        BigDecimal half = new BigDecimal("1E+600");
        assertInvalidInput(() -> calculate("MULTIPLY", half, half, new BigDecimal("1E-600")));
    }

    @Test
    void ordinaryArithmeticIsUnchangedByTheLimits() throws Exception {
        assertThat(calculate("ADD", 123.45, -23.45, 1)).isEqualTo("101");
        assertThat(calculate("ADD", 1.25, 1.25)).isEqualTo("2.5");
        assertThat(calculate("SUBTRACT", 5, 7.5)).isEqualTo("-2.5");
        assertThat(calculate("MULTIPLY", -4, 2.5, 100)).isEqualTo("-1000");
        assertThat(calculate("DIVIDE", 10, 4)).isEqualTo("2.5");
        assertThat(calculate("DIVIDE", 1, 3)).isEqualTo("0.3333333333333333");
        assertThat(calculateFrom("12.5", "ADD", 1)).isEqualTo("13.5");
        BigDecimal small = new BigDecimal("1E-1000");
        assertThat(calculate("ADD", small, small)).isEqualTo("0." + "0".repeat(999) + "2");
        assertThat(calculate("SUBTRACT", small, small)).isEqualTo("0");
        assertInvalidInput(() -> calculate("DIVIDE", 1, 0));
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
