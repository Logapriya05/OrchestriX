package com.orchestrix.workflow.domain;

import java.time.Instant;

/** A version without its definition and validation errors, which can be large and are not needed in a list. */
public record WorkflowVersionRow(Long id, int versionNumber, VersionStatus status, int schemaVersion,
                                 Instant createdAt, Instant validatedAt, Instant publishedAt) {
}
