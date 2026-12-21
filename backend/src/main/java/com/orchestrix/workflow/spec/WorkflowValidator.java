package com.orchestrix.workflow.spec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolRegistry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Validates a workflow DAG before it can be published or proposed. Manual definitions and
 * AI-generated proposals go through exactly this code, so the AI cannot skip any rule.
 *
 * Rules: schema version, 1..MAX_TASKS tasks, unique well-formed ids, allowlisted task types,
 * tool parameter schemas, parameter size, attempt limits, dependency references (existing,
 * no self, no duplicates), inputFrom must be a direct dependency, no cycles, bounded depth,
 * and (optionally) the caller's role is allowed to use every tool.
 */
@Component
public class WorkflowValidator {

    public static final int MAX_TASKS = 25;
    public static final int MAX_DEPTH = 10;
    public static final int MAX_PARAMS_BYTES = 8 * 1024;
    public static final int MAX_ATTEMPTS_LIMIT = 5;
    private static final Set<String> GRAPH_BLOCKING_CODES = Set.of(
            "NULL_TASK", "INVALID_TASK_ID", "DUPLICATE_TASK_ID", "UNKNOWN_DEPENDENCY", "SELF_DEPENDENCY");
    private static final Pattern TASK_ID = Pattern.compile("[a-z][a-z0-9_-]{0,39}");

    private final ToolRegistry tools;
    private final ObjectMapper mapper;

    public WorkflowValidator(ToolRegistry tools, ObjectMapper mapper) {
        this.tools = tools;
        this.mapper = mapper;
    }

    /** Structural and semantic validation, independent of who is asking. */
    public List<ValidationError> validate(WorkflowSpec spec) {
        List<ValidationError> errors = new ArrayList<>();
        if (spec.schemaVersion() == null || spec.schemaVersion() != WorkflowSpec.CURRENT_SCHEMA_VERSION) {
            errors.add(new ValidationError("schemaVersion", "UNSUPPORTED_SCHEMA_VERSION",
                    "schemaVersion must be " + WorkflowSpec.CURRENT_SCHEMA_VERSION));
        }
        List<TaskSpec> tasks = spec.tasksOrEmpty();
        if (tasks.isEmpty()) {
            errors.add(new ValidationError("tasks", "NO_TASKS", "A workflow needs at least one task"));
            return errors;
        }
        if (tasks.size() > MAX_TASKS) {
            errors.add(new ValidationError("tasks", "TOO_MANY_TASKS", "A workflow can have at most " + MAX_TASKS + " tasks"));
            return errors;
        }

        Set<String> ids = new HashSet<>();
        for (int i = 0; i < tasks.size(); i++) {
            TaskSpec task = tasks.get(i);
            String path = "tasks[" + i + "]";
            if (task == null) {
                errors.add(new ValidationError(path, "NULL_TASK", "Task must be an object"));
                continue;
            }
            if (task.id() == null || !TASK_ID.matcher(task.id()).matches()) {
                errors.add(new ValidationError(path + ".id", "INVALID_TASK_ID",
                        "id must start with a lowercase letter and use only a-z, 0-9, '-' or '_' (max 40)"));
            } else if (!ids.add(task.id())) {
                errors.add(new ValidationError(path + ".id", "DUPLICATE_TASK_ID", "Duplicate task id '" + task.id() + "'"));
            }
            validateTask(task, path, errors);
        }

        validateDependencies(tasks, ids, errors);
        // The graph check needs well-formed ids and references; skip it if those already failed.
        if (errors.stream().noneMatch(e -> GRAPH_BLOCKING_CODES.contains(e.code()))) {
            validateGraph(tasks, errors);
        }
        return errors;
    }

    /** Full validation plus: may a user with this role use every tool in the workflow? */
    public List<ValidationError> validateForRole(WorkflowSpec spec, WorkspaceRole role) {
        List<ValidationError> errors = new ArrayList<>(validate(spec));
        List<TaskSpec> tasks = spec.tasksOrEmpty();
        for (int i = 0; i < tasks.size(); i++) {
            TaskSpec task = tasks.get(i);
            if (task == null) {
                continue;
            }
            int index = i;
            tools.find(task.type()).map(ToolHandler::definition)
                    .filter(def -> !role.atLeast(def.requiredRole()))
                    .ifPresent(def -> errors.add(new ValidationError("tasks[" + index + "].type", "TOOL_NOT_PERMITTED",
                            "Tool '" + def.name() + "' requires the " + def.requiredRole() + " role")));
        }
        return errors;
    }

    private void validateTask(TaskSpec task, String path, List<ValidationError> errors) {
        ToolHandler handler = tools.find(task.type()).orElse(null);
        if (handler == null) {
            errors.add(new ValidationError(path + ".type", "UNKNOWN_TASK_TYPE",
                    "Task type '" + task.type() + "' is not an allowlisted tool"));
        } else {
            for (String problem : handler.validateParams(task.paramsOrEmpty())) {
                errors.add(new ValidationError(path + ".params", "INVALID_PARAMETER", problem));
            }
        }
        if (paramsSize(task) > MAX_PARAMS_BYTES) {
            errors.add(new ValidationError(path + ".params", "PARAMS_TOO_LARGE",
                    "Parameters exceed " + MAX_PARAMS_BYTES + " bytes"));
        }
        if (task.maxAttempts() != null && (task.maxAttempts() < 1 || task.maxAttempts() > MAX_ATTEMPTS_LIMIT)) {
            errors.add(new ValidationError(path + ".maxAttempts", "INVALID_MAX_ATTEMPTS",
                    "maxAttempts must be between 1 and " + MAX_ATTEMPTS_LIMIT));
        }
        Object inputFrom = task.paramsOrEmpty().get(ToolContext.INPUT_FROM);
        if (inputFrom != null && !task.dependsOnOrEmpty().contains(inputFrom.toString())) {
            errors.add(new ValidationError(path + ".params.inputFrom", "INPUT_NOT_A_DEPENDENCY",
                    "inputFrom must name one of this task's dependsOn entries"));
        }
    }

    private void validateDependencies(List<TaskSpec> tasks, Set<String> ids, List<ValidationError> errors) {
        for (int i = 0; i < tasks.size(); i++) {
            TaskSpec task = tasks.get(i);
            if (task == null) {
                continue;
            }
            Set<String> seen = new HashSet<>();
            for (String dep : task.dependsOnOrEmpty()) {
                String path = "tasks[" + i + "].dependsOn";
                if (dep == null || !ids.contains(dep)) {
                    errors.add(new ValidationError(path, "UNKNOWN_DEPENDENCY", "Unknown dependency '" + dep + "'"));
                } else if (dep.equals(task.id())) {
                    errors.add(new ValidationError(path, "SELF_DEPENDENCY", "A task cannot depend on itself"));
                } else if (!seen.add(dep)) {
                    errors.add(new ValidationError(path, "DUPLICATE_DEPENDENCY", "Duplicate dependency '" + dep + "'"));
                }
            }
        }
    }

    /**
     * Kahn's algorithm: repeatedly remove tasks with no remaining prerequisites. If some tasks are
     * never removed, they are on a cycle. The same pass computes the longest chain (depth).
     */
    private void validateGraph(List<TaskSpec> tasks, List<ValidationError> errors) {
        Map<String, Integer> remaining = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>();
        Map<String, Integer> depth = new HashMap<>();
        for (TaskSpec task : tasks) {
            remaining.put(task.id(), new HashSet<>(task.dependsOnOrEmpty()).size());
            for (String dep : new HashSet<>(task.dependsOnOrEmpty())) {
                dependents.computeIfAbsent(dep, k -> new ArrayList<>()).add(task.id());
            }
        }
        Deque<String> ready = new ArrayDeque<>();
        remaining.forEach((id, count) -> {
            if (count == 0) {
                ready.add(id);
                depth.put(id, 1);
            }
        });
        int visited = 0;
        int maxDepth = 0;
        while (!ready.isEmpty()) {
            String id = ready.poll();
            visited++;
            maxDepth = Math.max(maxDepth, depth.get(id));
            for (String next : dependents.getOrDefault(id, List.of())) {
                depth.merge(next, depth.get(id) + 1, Math::max);
                if (remaining.merge(next, -1, Integer::sum) == 0) {
                    ready.add(next);
                }
            }
        }
        if (visited < tasks.size()) {
            List<String> onCycle = remaining.entrySet().stream().filter(e -> e.getValue() > 0)
                    .map(Map.Entry::getKey).sorted().toList();
            errors.add(new ValidationError("tasks", "CYCLE", "Dependency cycle involving tasks " + onCycle));
        } else if (maxDepth > MAX_DEPTH) {
            errors.add(new ValidationError("tasks", "TOO_DEEP",
                    "Longest dependency chain is " + maxDepth + " tasks; the limit is " + MAX_DEPTH));
        }
    }

    private int paramsSize(TaskSpec task) {
        try {
            return mapper.writeValueAsBytes(task.paramsOrEmpty()).length;
        } catch (JsonProcessingException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** True if this task must wait for a human before running (task flag or tool policy). */
    public boolean requiresApproval(TaskSpec task) {
        return task.approvalFlag() || tools.find(task.type()).map(ToolHandler::definition)
                .map(ToolDefinition::requiresApproval).orElse(false);
    }
}
