package com.orchestrix.workflow.domain;

/**
 * DRAFT -> VALIDATED -> PUBLISHED -> ARCHIVED. Only a PUBLISHED version can be executed;
 * publishing a newer version archives the previous one. The JSON itself never changes.
 */
public enum VersionStatus {
    DRAFT, VALIDATED, PUBLISHED, ARCHIVED
}
