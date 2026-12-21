package com.orchestrix.identity;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.domain.UserRepository;
import com.orchestrix.identity.domain.WorkspaceMember;
import com.orchestrix.identity.domain.WorkspaceMemberRepository;
import com.orchestrix.identity.domain.WorkspaceRole;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The single place that decides whether a user may act in a workspace. Membership is read
 * from the database on every request (not trusted from the token), so removing a member or
 * disabling a user takes effect immediately.
 */
@Service
public class WorkspaceAccessService {

    private final WorkspaceMemberRepository members;
    private final UserRepository users;

    public WorkspaceAccessService(WorkspaceMemberRepository members, UserRepository users) {
        this.members = members;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public WorkspaceContext require(Long userId, Long workspaceId, WorkspaceRole minimumRole) {
        if (workspaceId == null) {
            throw ApiException.badRequest("X-Workspace-Id header is required");
        }
        boolean active = users.findById(userId).map(u -> u.isActive()).orElse(false);
        if (!active) {
            throw ApiException.forbidden("User account is not active");
        }
        WorkspaceMember member = members.findByWorkspaceIdAndUserId(workspaceId, userId)
                .orElseThrow(() -> ApiException.forbidden("You are not a member of this workspace"));
        if (!member.getRole().atLeast(minimumRole)) {
            throw ApiException.forbidden("This action requires the " + minimumRole + " role");
        }
        return new WorkspaceContext(workspaceId, userId, member.getRole());
    }

    /** Used by workers: does the user who started an execution still hold the role a tool needs? */
    @Transactional(readOnly = true)
    public Optional<WorkspaceRole> currentRole(Long userId, Long workspaceId) {
        boolean active = users.findById(userId).map(u -> u.isActive()).orElse(false);
        if (!active) {
            return Optional.empty();
        }
        return members.findByWorkspaceIdAndUserId(workspaceId, userId).map(WorkspaceMember::getRole);
    }
}
