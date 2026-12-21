package com.orchestrix.workflow.spec;

/**
 * One problem found in a workflow definition.
 *
 * @param path    where it is, e.g. "tasks[2].dependsOn"
 * @param code    stable machine-readable code, e.g. CYCLE, UNKNOWN_TASK_TYPE
 * @param message human-readable explanation
 */
public record ValidationError(String path, String code, String message) {
}
