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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Takes a few seconds on purpose, then passes its text on. The other tools finish in
 * milliseconds, so nobody could kill a worker in the middle of one. Only registered when
 * ORCHESTRIX_WAIT_TOOL_ENABLED=true, which scripts/crash-demo.mjs sets.
 */
@Component
@ConditionalOnProperty(name = "orchestrix.tools.wait-enabled", havingValue = "true")
public class WaitTool implements ToolHandler {

    static final int MAX_SECONDS = 5;

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "demo.wait", 1, "Wait a few seconds, then return the given text (crash demo only).",
            WorkspaceRole.MEMBER, false, Duration.ofSeconds(MAX_SECONDS + 1), true, 0,
            ToolOutput.result(Type.TEXT_OR_NUMBER, "The given text"),
            TextTransformTool.orderedMap("seconds", "Whole seconds to wait, 1 to " + MAX_SECONDS,
                    "text", "Text to return (max 200 chars); omit when using inputFrom",
                    "inputFrom", "Optional: id of a dependency whose 'result' is returned"),
            Map.of(), ToolAudit.ofParams("seconds"));

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public List<String> validateParams(Map<String, Object> params) {
        Object seconds = params == null ? null : params.get("seconds");
        return ParamRules.of(params)
                .onlyKeys(Set.of("seconds", "text", "inputFrom"))
                .check(seconds instanceof Integer s && s >= 1 && s <= MAX_SECONDS,
                        "'seconds' must be a whole number from 1 to " + MAX_SECONDS)
                .optionalString("text", 200)
                .requiredUnlessInputFrom("text")
                .errors();
    }

    @Override
    public Map<String, Object> execute(ToolContext context) throws ToolException {
        try {
            Thread.sleep(Duration.ofSeconds((Integer) context.params().get("seconds")));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ToolException.retryable("INTERRUPTED", "Wait was interrupted");
        }
        Object upstream = context.upstreamResult();
        return Map.of("result", upstream != null ? upstream : context.params().getOrDefault("text", ""));
    }
}
