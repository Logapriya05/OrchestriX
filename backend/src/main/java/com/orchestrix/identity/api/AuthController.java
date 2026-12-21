package com.orchestrix.identity.api;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.domain.User;
import com.orchestrix.identity.domain.UserRepository;
import com.orchestrix.identity.domain.WorkspaceMemberRepository;
import com.orchestrix.identity.domain.WorkspaceRepository;
import com.orchestrix.identity.security.TokenService;
import com.orchestrix.identity.security.WorkspaceContextResolver;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class AuthController {

    private final UserRepository users;
    private final WorkspaceMemberRepository members;
    private final WorkspaceRepository workspaces;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;

    public AuthController(UserRepository users, WorkspaceMemberRepository members, WorkspaceRepository workspaces,
                          PasswordEncoder passwordEncoder, TokenService tokens) {
        this.users = users;
        this.members = members;
        this.workspaces = workspaces;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
    }

    public record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 200) String password) {
    }

    public record WorkspaceMembershipDto(Long id, String name, String role) {
    }

    public record UserDto(Long id, String email, String displayName, List<WorkspaceMembershipDto> workspaces) {
    }

    public record LoginResponse(String token, Instant expiresAt, UserDto user) {
    }

    @PostMapping("/auth/login")
    @Transactional(readOnly = true)
    public LoginResponse login(@Valid @RequestBody LoginRequest request) {
        // Same message for unknown email and wrong password, so the endpoint does not reveal which emails exist.
        User user = users.findByEmailIgnoreCase(request.email().trim())
                .filter(u -> passwordEncoder.matches(request.password(), u.getPasswordHash()))
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "Unauthorized", "Invalid email or password"));
        TokenService.IssuedToken token = tokens.issue(user);
        return new LoginResponse(token.value(), token.expiresAt(), toDto(user));
    }

    @GetMapping("/me")
    @Transactional(readOnly = true)
    public UserDto me() {
        User user = users.findById(WorkspaceContextResolver.currentUserId())
                .filter(User::isActive)
                .orElseThrow(() -> ApiException.forbidden("User account is not active"));
        return toDto(user);
    }

    private UserDto toDto(User user) {
        List<WorkspaceMembershipDto> memberships = members.findByUserId(user.getId()).stream()
                .map(m -> new WorkspaceMembershipDto(m.getWorkspaceId(),
                        workspaces.findById(m.getWorkspaceId()).map(w -> w.getName()).orElse("?"),
                        m.getRole().name()))
                .toList();
        return new UserDto(user.getId(), user.getEmail(), user.getDisplayName(), memberships);
    }
}
