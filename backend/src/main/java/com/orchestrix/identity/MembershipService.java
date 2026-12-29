package com.orchestrix.identity;

import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.identity.domain.EmailAddress;
import com.orchestrix.identity.domain.User;
import com.orchestrix.identity.domain.UserRepository;
import com.orchestrix.identity.domain.Workspace;
import com.orchestrix.identity.domain.WorkspaceMember;
import com.orchestrix.identity.domain.WorkspaceMemberRepository;
import com.orchestrix.identity.domain.WorkspaceRepository;
import com.orchestrix.identity.domain.WorkspaceRole;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Accounts, workspaces and who belongs to them. Every change is audited; a workspace always keeps an admin. */
@Service
public class MembershipService {

    static final int MAX_WORKSPACES_PER_USER = 10;
    static final int MAX_MEMBERS = 200;

    private final UserRepository users;
    private final WorkspaceRepository workspaces;
    private final WorkspaceMemberRepository members;
    private final PasswordEncoder passwords;
    private final EventRecorder events;
    private final boolean selfService;

    public MembershipService(UserRepository users, WorkspaceRepository workspaces, WorkspaceMemberRepository members,
                             PasswordEncoder passwords, EventRecorder events, OrchestrixProperties properties) {
        this.users = users;
        this.workspaces = workspaces;
        this.members = members;
        this.passwords = passwords;
        this.events = events;
        this.selfService = properties.security().selfService();
    }

    public record MemberDto(Long userId, String email, String displayName, String role) {
    }

    /** Creates the account and a first workspace that it administers. */
    @Transactional
    public void register(String email, String password, String displayName) {
        requireSelfService();
        String canonicalEmail = EmailAddress.canonical(email);
        // Compared by the database without regard to case: stricter than sign-in, so near-duplicates stay refused.
        if (users.existsByEmailIgnoreCase(canonicalEmail)) {
            throw emailTaken();
        }
        User user;
        try {
            user = users.saveAndFlush(new User(canonicalEmail, passwords.encode(password), displayName));
        } catch (DataIntegrityViolationException e) {
            throw emailTaken(); // two requests for the same address at once
        }
        // "X's workspace" always fits: names are at most 80 characters and the column holds 100.
        createFor(user.getId(), displayName + "'s workspace");
    }

    @Transactional
    public Long createWorkspace(Long userId, String name) {
        requireSelfService();
        users.findById(userId).filter(User::isActive).orElseThrow(() -> ApiException.forbidden("User account is not active"));
        if (members.countByUserIdAndRole(userId, WorkspaceRole.ADMIN) >= MAX_WORKSPACES_PER_USER) {
            throw ApiException.conflict("You already administer " + MAX_WORKSPACES_PER_USER + " workspaces");
        }
        return createFor(userId, name);
    }

    private Long createFor(Long userId, String name) {
        Workspace workspace = workspaces.saveAndFlush(new Workspace(name));
        members.saveAndFlush(new WorkspaceMember(workspace.getId(), userId, WorkspaceRole.ADMIN));
        events.audit(workspace.getId(), Actor.user(userId), "WORKSPACE_CREATED", "WORKSPACE", workspace.getId(), null,
                Map.of("name", name));
        return workspace.getId();
    }

    @Transactional(readOnly = true)
    public List<MemberDto> list(WorkspaceContext ctx) {
        List<WorkspaceMember> list = members.findByWorkspaceIdOrderByUserIdAsc(ctx.workspaceId());
        Map<Long, User> byId = users.findAllById(list.stream().map(WorkspaceMember::getUserId).toList()).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        return list.stream().map(m -> new MemberDto(m.getUserId(), byId.get(m.getUserId()).getEmail(),
                byId.get(m.getUserId()).getDisplayName(), m.getRole().name())).toList();
    }

    /** Adds someone who already has an account. There is no invitation email. */
    @Transactional
    public void add(WorkspaceContext admin, String email, WorkspaceRole role) {
        lock(admin);
        User user = users.findByEmail(EmailAddress.canonical(email)).filter(User::isActive)
                .orElseThrow(() -> ApiException.notFound("An account for this email address"));
        if (members.findByWorkspaceIdAndUserId(admin.workspaceId(), user.getId()).isPresent()) {
            throw ApiException.conflict("This person is already a member");
        }
        if (members.findByWorkspaceIdOrderByUserIdAsc(admin.workspaceId()).size() >= MAX_MEMBERS) {
            throw ApiException.conflict("A workspace can have at most " + MAX_MEMBERS + " members");
        }
        members.saveAndFlush(new WorkspaceMember(admin.workspaceId(), user.getId(), role));
        record(admin, "MEMBER_ADDED", user.getId(), Map.of("role", role.name()));
    }

    @Transactional
    public void changeRole(WorkspaceContext admin, Long userId, WorkspaceRole role) {
        lock(admin);
        WorkspaceMember member = require(admin, userId);
        WorkspaceRole previous = member.getRole();
        if (previous == role) {
            return;
        }
        keepOneAdmin(member);
        member.changeRole(role);
        record(admin, "MEMBER_ROLE_CHANGED", userId, Map.of("from", previous.name(), "to", role.name()));
    }

    /** Takes effect at once: the person's requests are refused and their queued tasks fail with NOT_AUTHORIZED. */
    @Transactional
    public void remove(WorkspaceContext admin, Long userId) {
        lock(admin);
        WorkspaceMember member = require(admin, userId);
        keepOneAdmin(member);
        members.delete(member);
        record(admin, "MEMBER_REMOVED", userId, Map.of("role", member.getRole().name()));
    }

    private void lock(WorkspaceContext admin) {
        requireSelfService();
        workspaces.lockById(admin.workspaceId()).orElseThrow();
        // Checked again under the lock: this admin may have been demoted while waiting for it.
        if (members.findByWorkspaceIdAndUserId(admin.workspaceId(), admin.userId())
                .filter(m -> m.getRole() == WorkspaceRole.ADMIN).isEmpty()) {
            throw ApiException.forbidden("This action requires the ADMIN role");
        }
    }

    private WorkspaceMember require(WorkspaceContext admin, Long userId) {
        return members.findByWorkspaceIdAndUserId(admin.workspaceId(), userId)
                .orElseThrow(() -> ApiException.notFound("Member " + userId));
    }

    private void keepOneAdmin(WorkspaceMember member) {
        if (member.getRole() == WorkspaceRole.ADMIN
                && members.countByWorkspaceIdAndRole(member.getWorkspaceId(), WorkspaceRole.ADMIN) == 1) {
            throw ApiException.conflict("A workspace needs at least one admin");
        }
    }

    private void record(WorkspaceContext admin, String action, Long userId, Map<String, ?> details) {
        events.audit(admin.workspaceId(), Actor.user(admin.userId()), action, "USER", userId, null, details);
    }

    private void requireSelfService() {
        if (!selfService) {
            throw ApiException.forbidden("Accounts and members cannot be changed on this server");
        }
    }

    private static ApiException emailTaken() {
        return ApiException.conflict("An account with this email address already exists");
    }
}
