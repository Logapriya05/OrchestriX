package com.orchestrix.identity.api;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.limits.SlidingWindow;
import com.orchestrix.identity.MembershipService;
import com.orchestrix.identity.domain.EmailAddress;
import com.orchestrix.identity.domain.User;
import com.orchestrix.identity.domain.UserRepository;
import com.orchestrix.identity.domain.WorkspaceMemberRepository;
import com.orchestrix.identity.domain.WorkspaceRepository;
import com.orchestrix.identity.security.LoginThrottle;
import com.orchestrix.identity.security.SessionStore;
import com.orchestrix.identity.security.TokenService;
import com.orchestrix.identity.security.WorkspaceContextResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class AuthController {

    private static final int REGISTRATIONS_PER_MINUTE = 5;

    private final UserRepository users;
    private final WorkspaceMemberRepository members;
    private final WorkspaceRepository workspaces;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final SessionStore sessions;
    private final LoginThrottle throttle;
    private final MembershipService memberships;
    private final SlidingWindow registrations;
    private final TransactionTemplate readOnly;
    private final boolean selfService;
    private final boolean demoAccountsEnabled;
    /** Hash of a random value, checked when the email is unknown so both cases take the same time. */
    private final String dummyHash;

    public AuthController(UserRepository users, WorkspaceMemberRepository members, WorkspaceRepository workspaces,
                          PasswordEncoder passwordEncoder, TokenService tokens, SessionStore sessions, LoginThrottle throttle,
                          MembershipService memberships, OrchestrixProperties properties, Clock clock,
                          Environment environment, PlatformTransactionManager transactionManager) {
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.memberships = memberships;
        this.registrations = new SlidingWindow(clock);
        this.selfService = properties.security().selfService();
        this.demoAccountsEnabled = environment.acceptsProfiles(Profiles.of("demo"));
        this.users = users;
        this.members = members;
        this.workspaces = workspaces;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.sessions = sessions;
        this.throttle = throttle;
        this.dummyHash = passwordEncoder.encode(java.util.UUID.randomUUID().toString());
    }

    public record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 200) String password) {
    }

    /** bcrypt reads at most 72 bytes, so a longer password would be cut off without notice. */
    public record RegisterRequest(@NotBlank @Email @Size(max = 254) String email,
                                  @NotBlank @Size(min = 12, max = 72) String password,
                                  @NotBlank @Size(max = 80) String displayName) {
    }

    /**
     * Lets the sign-in page hide what this server does not offer. demoAccountsEnabled is true only in the demo
     * profile. A local server that opted in to the seed answers false: it should not advertise its logins.
     */
    public record AuthOptions(boolean selfService, boolean demoAccountsEnabled) {
    }

    @GetMapping("/auth/options")
    public AuthOptions options() {
        return new AuthOptions(selfService, demoAccountsEnabled);
    }

    @PostMapping("/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    public void register(@Valid @RequestBody RegisterRequest request, HttpServletRequest http) {
        if (request.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw ApiException.badRequest("The password is too long");
        }
        // Checked before the slow password hash, so repeated calls cannot keep the CPU busy.
        long waitMs = registrations.tryAcquire(http.getRemoteAddr(), REGISTRATIONS_PER_MINUTE);
        if (waitMs > 0) {
            throw ApiException.tooManyRequests("Too many registrations. Try again later.").retryAfter((waitMs + 999) / 1000);
        }
        memberships.register(request.email(), request.password(), request.displayName().strip());
    }

    public record WorkspaceMembershipDto(Long id, String name, String role) {
    }

    public record UserDto(Long id, String email, String displayName, List<WorkspaceMembershipDto> workspaces) {
    }

    public record LoginResponse(String token, Instant expiresAt, UserDto user) {
    }

    /**
     * Not @Transactional on purpose: the password check is slow by design and must not hold a DB connection.
     * The user is read before it and the workspaces after it, each with a connection of its own.
     */
    @PostMapping("/auth/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        String email = EmailAddress.canonical(request.email());
        // Remote address, not X-Forwarded-For: a client could forge that header. Behind a trusted proxy,
        // configure server.forward-headers-strategy so this becomes the real client address.
        String ip = http.getRemoteAddr();
        OptionalLong blocked = throttle.tryStart(email, ip);
        if (blocked.isPresent()) {
            throw ApiException.tooManyRequests("Too many failed sign-in attempts. Try again later.")
                    .retryAfter(blocked.getAsLong());
        }
        Optional<User> found = users.findByEmail(email);
        // Always run one bcrypt check, so an unknown email is not answered faster than a wrong password.
        boolean passwordOk = passwordEncoder.matches(request.password(), found.map(User::getPasswordHash).orElse(dummyHash));
        // Same message for unknown email, wrong password and disabled account: no account enumeration.
        User user = found.filter(u -> passwordOk).filter(User::isActive).orElseThrow(AuthController::invalidLogin);
        TokenService.IssuedToken token = tokens.issue(user).orElseThrow(AuthController::invalidLogin);
        throttle.recordSuccess(email, ip);
        return new LoginResponse(token.value(), token.expiresAt(), readOnly.execute(tx -> toDto(user)));
    }

    private static ApiException invalidLogin() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "Unauthorized", "Invalid email or password");
    }

    /** Ends this session only. The user stays signed in on other devices. */
    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@AuthenticationPrincipal Jwt token) {
        sessions.close(UUID.fromString(token.getId()));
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
