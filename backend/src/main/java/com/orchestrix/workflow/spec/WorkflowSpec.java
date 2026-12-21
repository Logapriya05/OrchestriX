package com.orchestrix.workflow.spec;

import java.util.List;

/** The workflow definition JSON: {"schemaVersion": 1, "tasks": [ ... ]}. */
public record WorkflowSpec(Integer schemaVersion, List<TaskSpec> tasks) {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    public List<TaskSpec> tasksOrEmpty() {
        return tasks == null ? List.of() : tasks;
    }
}
