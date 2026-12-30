package com.orchestrix.identity.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Runs after the token's signature and expiry were checked. A token whose session has ended counts as no token, so protected
 * addresses answer 401 and public ones still work.
 */
class SessionFilter extends OncePerRequestFilter {

    private final SessionStore sessions;
    private final HandlerExceptionResolver errors;

    SessionFilter(SessionStore sessions, HandlerExceptionResolver errors) {
        this.sessions = sessions;
        this.errors = errors;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            boolean open;
            try {
                open = sessionId(jwt).filter(id -> sessions.isOpen(id, Long.valueOf(jwt.getSubject()))).isPresent();
            } catch (RuntimeException e) {
                // Without a database nobody can say whether the session is open. A 401 would sign everyone out, so this
                // goes to GlobalExceptionHandler, which answers 503.
                errors.resolveException(request, response, null, e);
                return;
            }
            if (!open) {
                SecurityContextHolder.clearContext();
            }
        }
        chain.doFilter(request, response);
    }

    /** Empty for a token from before sessions existed. */
    static Optional<UUID> sessionId(Jwt jwt) {
        return Optional.ofNullable(jwt.getId()).map(UUID::fromString);
    }
}
