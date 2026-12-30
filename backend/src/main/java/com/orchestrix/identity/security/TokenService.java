package com.orchestrix.identity.security;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.identity.domain.User;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/** Issues tokens. The subject is the user id, the token id is the session. Workspace roles are NOT put in the token on purpose. */
@Service
public class TokenService {

    private final JwtEncoder encoder;
    private final SessionStore sessions;
    private final Clock clock;
    private final Duration ttl;

    public TokenService(JwtEncoder encoder, SessionStore sessions, Clock clock, OrchestrixProperties properties) {
        this.encoder = encoder;
        this.sessions = sessions;
        this.clock = clock;
        this.ttl = Duration.ofMinutes(properties.security().tokenTtlMinutes());
    }

    /** Empty when the account was disabled or its password changed since the user was read. */
    public Optional<IssuedToken> issue(User user) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(ttl);
        return sessions.open(user, expiresAt).map(session -> sign(user, session, now, expiresAt));
    }

    private IssuedToken sign(User user, UUID session, Instant now, Instant expiresAt) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .id(session.toString())
                .issuer("orchestrix")
                .subject(String.valueOf(user.getId()))
                .claim("email", user.getEmail())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new IssuedToken(token, expiresAt);
    }

    public record IssuedToken(String value, Instant expiresAt) {
    }
}
