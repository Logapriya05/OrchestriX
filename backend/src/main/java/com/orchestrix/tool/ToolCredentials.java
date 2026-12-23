package com.orchestrix.tool;

import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Hands each tool its own secrets and nobody else's: the worker puts only {@link #of} the running
 * tool into its ToolContext. Checked at startup, so a tool with a missing secret stops the server
 * instead of failing later in the middle of a run, and a tool cannot be given more than it declares.
 */
@Component
public class ToolCredentials {

    private final Map<String, Map<String, String>> byTool;

    public ToolCredentials(ToolSettings settings, ToolRegistry tools) {
        this.byTool = settings.credentials();
        for (ToolHandler handler : tools.all()) {
            ToolDefinition tool = handler.definition();
            Map<String, String> given = of(tool.name());
            tool.credentials().forEach((name, variable) -> {
                if (given.get(name) == null || given.get(name).isBlank()) {
                    throw new IllegalStateException("Tool " + tool.name() + " needs '" + name + "', but " + variable + " is not set");
                }
            });
            given.keySet().stream().filter(name -> !tool.credentials().containsKey(name)).findAny().ifPresent(name -> {
                throw new IllegalStateException("Tool " + tool.name() + " is given '" + name + "', which it does not declare");
            });
        }
    }

    public Map<String, String> of(String toolName) {
        return byTool.getOrDefault(toolName, Map.of());
    }
}
