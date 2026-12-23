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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Pure, deterministic text operations. */
@Component
public class TextTransformTool implements ToolHandler {

    static final Set<String> OPERATIONS = Set.of("UPPERCASE", "LOWERCASE", "REVERSE", "TRIM", "WORD_COUNT");
    static final int MAX_TEXT = 5000;

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "text.transform", 1, "Transform text: uppercase, lowercase, reverse, trim or count words.",
            WorkspaceRole.MEMBER, false, Duration.ofSeconds(2), true, 0,
            ToolOutput.result(Type.TEXT_OR_NUMBER, "The new text, or the word count"),
            orderedMap("operation", "One of UPPERCASE, LOWERCASE, REVERSE, TRIM, WORD_COUNT",
                    "text", "Input text (max 5000 chars); omit when using inputFrom",
                    "inputFrom", "Optional: id of a dependency whose 'result' is used as the text"),
            Map.of(), ToolAudit.ofParams("operation"));

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public List<String> validateParams(Map<String, Object> params) {
        return ParamRules.of(params)
                .onlyKeys(Set.of("operation", "text", "inputFrom"))
                .requiredEnum("operation", OPERATIONS)
                .optionalString("text", MAX_TEXT)
                .requiredUnlessInputFrom("text")
                .errors();
    }

    @Override
    public Map<String, Object> execute(ToolContext context) throws ToolException {
        Object upstream = context.upstreamResult();
        String text = upstream != null ? upstream.toString() : (String) context.params().get("text");
        if (text == null) {
            throw ToolException.permanent("INVALID_INPUT", "No input text available");
        }
        if (text.length() > MAX_TEXT) {
            throw ToolException.permanent("INVALID_INPUT", "Input text exceeds " + MAX_TEXT + " characters");
        }
        Object result = switch ((String) context.params().get("operation")) {
            case "UPPERCASE" -> text.toUpperCase(Locale.ROOT);
            case "LOWERCASE" -> text.toLowerCase(Locale.ROOT);
            case "REVERSE" -> new StringBuilder(text).reverse().toString();
            case "TRIM" -> text.strip();
            case "WORD_COUNT" -> text.isBlank() ? 0 : text.strip().split("\\s+").length;
            default -> throw ToolException.permanent("INVALID_INPUT", "Unsupported operation");
        };
        return Map.of("result", result);
    }

    static Map<String, String> orderedMap(String... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
