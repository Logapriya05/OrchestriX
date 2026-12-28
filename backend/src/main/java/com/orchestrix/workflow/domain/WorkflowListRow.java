package com.orchestrix.workflow.domain;

/** One row of the workflow list: the workflow with its newest and its published version number (null if none). */
public record WorkflowListRow(WorkflowDefinition workflow, Integer latestVersion, Integer publishedVersion) {
}
