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
import org.springframework.stereotype.Component;

/**
 * Represents an outward-facing, irreversible action (sending a message). It never sends anything;
 * it records what would have been sent. Because the real version would be irreversible, the tool
 * always requires human approval before it can run.
 */
@Component
public class MockNotifyTool implements ToolHandler {

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "notify.mock", 1, "Send a notification (simulated). Always requires human approval.",
            WorkspaceRole.MEMBER, true, Duration.ofSeconds(2), false, 60,
            Map.of("result", ToolOutput.required(Type.TEXT, "What was recorded"),
                    "simulated", ToolOutput.required(Type.BOOLEAN, "Always true"),
                    "preview", ToolOutput.required(Type.TEXT, "The message text"),
                    "idempotencyKey", ToolOutput.required(Type.TEXT, "Key a real provider would receive")),
            TextTransformTool.orderedMap("channel", "One of EMAIL, SLACK",
                    "message", "Message text (max 500 chars); omit when using inputFrom",
                    "inputFrom", "Optional: id of a dependency whose 'result' is used as the message"),
            Map.of(), ToolAudit.ofParams("channel").andOutputs("idempotencyKey"));

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public List<String> validateParams(Map<String, Object> params) {
        return ParamRules.of(params)
                .onlyKeys(Set.of("channel", "message", "inputFrom"))
                .requiredEnum("channel", Set.of("EMAIL", "SLACK"))
                .optionalString("message", 500)
                .requiredUnlessInputFrom("message")
                .errors();
    }

    @Override
    public Map<String, Object> execute(ToolContext context) throws ToolException {
        Object upstream = context.upstreamResult();
        String message = upstream != null ? upstream.toString() : (String) context.params().get("message");
        if (message == null || message.isBlank()) {
            throw ToolException.permanent("INVALID_INPUT", "Message is empty");
        }
        String preview = message.length() > 500 ? message.substring(0, 500) : message;
        return Map.of("result", "simulated " + context.params().get("channel") + " notification recorded",
                "simulated", true, "preview", preview, "idempotencyKey", context.idempotencyKey());
    }
}
