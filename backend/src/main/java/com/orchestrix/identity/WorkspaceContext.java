package com.orchestrix.identity;

import com.orchestrix.identity.domain.WorkspaceRole;

/** The authenticated caller acting inside one workspace, after membership was verified. */
public record WorkspaceContext(Long workspaceId, Long userId, WorkspaceRole role) {

    public boolean hasRole(WorkspaceRole required) {
        return role.atLeast(required);
    }
}
