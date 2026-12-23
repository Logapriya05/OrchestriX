package com.orchestrix.identity.api;

import com.orchestrix.identity.MembershipService;
import com.orchestrix.identity.MembershipService.MemberDto;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.identity.security.CurrentWorkspace;
import com.orchestrix.identity.security.WorkspaceContextResolver;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Workspaces and their members. Any member may see who else is in; only an ADMIN may change it. */
@RestController
@RequestMapping("/api/v1")
public class WorkspaceController {

    private final MembershipService memberships;

    public WorkspaceController(MembershipService memberships) {
        this.memberships = memberships;
    }

    public record CreateWorkspaceRequest(@NotBlank @Size(max = 100) String name) {
    }

    public record AddMemberRequest(@NotBlank @Size(max = 254) String email, @NotNull WorkspaceRole role) {
    }

    public record ChangeRoleRequest(@NotNull WorkspaceRole role) {
    }

    @PostMapping("/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> create(@Valid @RequestBody CreateWorkspaceRequest request) {
        return Map.of("id", memberships.createWorkspace(WorkspaceContextResolver.currentUserId(), request.name().strip()));
    }

    @GetMapping("/members")
    public List<MemberDto> list(@CurrentWorkspace WorkspaceContext ws) {
        return memberships.list(ws);
    }

    @PostMapping("/members")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void add(@CurrentWorkspace(role = WorkspaceRole.ADMIN) WorkspaceContext ws, @Valid @RequestBody AddMemberRequest request) {
        memberships.add(ws, request.email().strip(), request.role());
    }

    @PatchMapping("/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changeRole(@CurrentWorkspace(role = WorkspaceRole.ADMIN) WorkspaceContext ws, @PathVariable Long userId,
                           @Valid @RequestBody ChangeRoleRequest request) {
        memberships.changeRole(ws, userId, request.role());
    }

    @DeleteMapping("/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@CurrentWorkspace(role = WorkspaceRole.ADMIN) WorkspaceContext ws, @PathVariable Long userId) {
        memberships.remove(ws, userId);
    }
}
