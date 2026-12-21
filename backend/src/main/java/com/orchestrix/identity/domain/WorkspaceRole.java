package com.orchestrix.identity.domain;

/**
 * Ordered from least to most privileged, so "at least OPERATOR" is a simple ordinal comparison.
 * MEMBER: create, run, approve, cancel own workflows. OPERATOR: also inspect failures, retry, cancel any.
 * ADMIN: everything an operator can do (member management is deferred).
 */
public enum WorkspaceRole {
    MEMBER, OPERATOR, ADMIN;

    public boolean atLeast(WorkspaceRole required) {
        return this.ordinal() >= required.ordinal();
    }
}
