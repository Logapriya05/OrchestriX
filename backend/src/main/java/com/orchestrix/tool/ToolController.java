package com.orchestrix.tool;

import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.security.CurrentWorkspace;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tools")
public class ToolController {

    private final ToolRegistry registry;

    public ToolController(ToolRegistry registry) {
        this.registry = registry;
    }

    public record ToolDto(String name, int version, String description, String requiredRole,
                          boolean requiresApproval, long timeoutMs, boolean idempotent, int rateLimitPerMinute,
                          Map<String, ToolOutput> outputs, Map<String, String> parameters) {
    }

    @GetMapping
    public List<ToolDto> list(@CurrentWorkspace WorkspaceContext workspace) {
        return registry.all().stream().map(ToolHandler::definition)
                .map(d -> new ToolDto(d.name(), d.version(), d.description(), d.requiredRole().name(),
                        d.requiresApproval(), d.timeout().toMillis(), d.idempotent(), d.rateLimitPerMinute(),
                        d.outputs(), d.parameters()))
                .toList();
    }
}
