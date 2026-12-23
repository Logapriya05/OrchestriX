package com.orchestrix.tool.handlers;

import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ParamRules;
import com.orchestrix.tool.ToolAudit;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolException;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolOutput;
import com.orchestrix.tool.ToolOutput.Type;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Deterministic arithmetic with BigDecimal (no floating-point surprises). */
@Component
public class ArithmeticTool implements ToolHandler {

    static final Set<String> OPERATIONS = Set.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE");

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "math.arithmetic", 1, "Add, subtract, multiply or divide a list of numbers.",
            WorkspaceRole.MEMBER, false, Duration.ofSeconds(2), true, 0,
            ToolOutput.result(Type.TEXT, "The number, as text"),
            TextTransformTool.orderedMap("operation", "One of ADD, SUBTRACT, MULTIPLY, DIVIDE",
                    "operands", "List of 1-10 numbers",
                    "inputFrom", "Optional: id of a dependency whose numeric 'result' becomes the first operand"),
            Map.of(), ToolAudit.ofParams("operation"));

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public List<String> validateParams(Map<String, Object> params) {
        Object operands = params == null ? null : params.get("operands");
        boolean validOperands = operands instanceof List<?> list && !list.isEmpty() && list.size() <= 10
                && list.stream().allMatch(v -> v instanceof Number);
        return ParamRules.of(params)
                .onlyKeys(Set.of("operation", "operands", "inputFrom"))
                .requiredEnum("operation", OPERATIONS)
                .check(validOperands, "'operands' must be a list of 1-10 numbers")
                .errors();
    }

    @Override
    public Map<String, Object> execute(ToolContext context) throws ToolException {
        List<BigDecimal> values = new ArrayList<>();
        Object upstream = context.upstreamResult();
        if (upstream != null) {
            values.add(toDecimal(upstream));
        }
        for (Object operand : (List<?>) context.params().get("operands")) {
            values.add(toDecimal(operand));
        }
        if (values.size() < 2) {
            throw ToolException.permanent("INVALID_INPUT", "At least two numbers are required");
        }
        BigDecimal result = values.get(0);
        String operation = (String) context.params().get("operation");
        for (BigDecimal next : values.subList(1, values.size())) {
            result = switch (operation) {
                case "ADD" -> result.add(next);
                case "SUBTRACT" -> result.subtract(next);
                case "MULTIPLY" -> result.multiply(next);
                case "DIVIDE" -> {
                    if (next.signum() == 0) {
                        throw ToolException.permanent("INVALID_INPUT", "Division by zero");
                    }
                    yield result.divide(next, MathContext.DECIMAL64);
                }
                default -> throw ToolException.permanent("INVALID_INPUT", "Unsupported operation");
            };
        }
        return Map.of("result", result.stripTrailingZeros().toPlainString());
    }

    private static BigDecimal toDecimal(Object value) throws ToolException {
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
            throw ToolException.permanent("INVALID_INPUT", "Not a number: " + value);
        }
    }
}
