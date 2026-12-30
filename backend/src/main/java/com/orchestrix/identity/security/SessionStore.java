package com.orchestrix.identity.security;

import com.orchestrix.identity.domain.User;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The signed-in sessions. The signature proves that this server issued a token; the row here proves that it still counts.
 * A new password or status deletes the user's rows with a database trigger (V13), RetentionJob deletes expired ones.
 */
@Component
public class SessionStore {

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public SessionStore(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Empty when the account changed after the password was checked. FOR SHARE makes this wait for a change in progress and
     * read its result, and makes a later change wait for this row, so no session of the old password can survive.
     */
    Optional<UUID> open(User user, Instant expiresAt) {
        UUID id = UUID.randomUUID();
        int rows = jdbc.update("""
                INSERT INTO user_sessions (id, user_id, expires_at)
                SELECT ?, u.id, ? FROM users u WHERE u.id = ? AND u.status = 'ACTIVE' AND u.password_hash = ? FOR SHARE""",
                id, Timestamp.from(expiresAt), user.getId(), user.getPasswordHash());
        return rows == 1 ? Optional.of(id) : Optional.empty();
    }

    boolean isOpen(UUID id, Long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM user_sessions WHERE id = ? AND user_id = ? AND expires_at > ?)",
                Boolean.class, id, userId, Timestamp.from(clock.instant())));
    }

    public void close(UUID id) {
        jdbc.update("DELETE FROM user_sessions WHERE id = ?", id);
    }
}
