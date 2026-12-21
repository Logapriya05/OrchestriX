package com.orchestrix.tool;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * The allowlist. Spring injects every ToolHandler bean; any task type not in this map is
 * rejected by validation and can never be executed.
 */
@Component
public class ToolRegistry {

    private final Map<String, ToolHandler> handlers = new TreeMap<>();

    public ToolRegistry(List<ToolHandler> handlerBeans) {
        for (ToolHandler handler : handlerBeans) {
            String name = handler.definition().name();
            if (handlers.put(name, handler) != null) {
                throw new IllegalStateException("Duplicate tool name: " + name);
            }
        }
    }

    public Optional<ToolHandler> find(String name) {
        return Optional.ofNullable(name).map(handlers::get);
    }

    public boolean contains(String name) {
        return name != null && handlers.containsKey(name);
    }

    public Collection<ToolHandler> all() {
        return handlers.values();
    }
}
