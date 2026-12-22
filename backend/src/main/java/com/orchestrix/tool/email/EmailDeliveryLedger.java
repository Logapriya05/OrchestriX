package com.orchestrix.tool.email;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Remembers what happened to each task's email, in email_deliveries. Every method is one SQL
 * statement that commits on its own: the row must be durable before the provider is called.
 *
 * A try that may have reached the provider (timeout, crash, 5xx) stays IN_FLIGHT, and later tries
 * repeat the same provider key, which the provider deduplicates for 24 hours. After that a repeat
 * could send a second email, so the ledger refuses.
 */
@Component
@EmailEnabled
public class EmailDeliveryLedger {

    /** Shorter than the provider's 24 hours, to leave room for slow requests and clock differences. */
    static final int KEY_LIFETIME_HOURS = 23;

    private final JdbcTemplate jdbc;

    public EmailDeliveryLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public sealed interface Reservation {

        /** @param firstUse no earlier try used this key, so a refusal proves that nothing was sent */
        record Send(UUID providerKey, int tries, boolean firstUse) implements Reservation {
        }

        record AlreadySent(String providerMessageId) implements Reservation {
        }

        /** An earlier try may have been delivered and the provider no longer remembers its key. */
        record Unknown() implements Reservation {
        }
    }

    /** Call before contacting the provider. */
    public Reservation reserve(long taskExecutionId) {
        List<Reservation> send = jdbc.query("""
                INSERT INTO email_deliveries AS d
                    (task_execution_id, provider_key, status, first_attempt_at, last_attempt_at)
                VALUES (?, ?, 'IN_FLIGHT', now(), now())
                ON CONFLICT (task_execution_id) DO UPDATE SET
                    provider_key = CASE WHEN d.status = 'NOT_SENT' THEN EXCLUDED.provider_key ELSE d.provider_key END,
                    first_attempt_at = CASE WHEN d.status = 'NOT_SENT' THEN now() ELSE d.first_attempt_at END,
                    last_attempt_at = now(),
                    status = 'IN_FLIGHT',
                    tries = d.tries + 1
                WHERE d.status = 'NOT_SENT'
                   OR (d.status = 'IN_FLIGHT' AND d.first_attempt_at > now() - make_interval(hours => ?))
                RETURNING provider_key, tries, first_attempt_at = last_attempt_at AS first_use
                """,
                (row, i) -> new Reservation.Send(row.getObject("provider_key", UUID.class), row.getInt("tries"),
                        row.getBoolean("first_use")),
                taskExecutionId, UUID.randomUUID(), KEY_LIFETIME_HOURS);
        if (!send.isEmpty()) {
            return send.get(0);
        }
        return jdbc.queryForObject("SELECT status, provider_message_id FROM email_deliveries WHERE task_execution_id = ?",
                (row, i) -> row.getString("status").equals("SENT")
                        ? new Reservation.AlreadySent(row.getString("provider_message_id"))
                        : new Reservation.Unknown(),
                taskExecutionId);
    }

    public void markSent(long taskExecutionId, String providerMessageId) {
        jdbc.update("""
                UPDATE email_deliveries SET status = 'SENT', sent_at = now(), provider_message_id = ?
                WHERE task_execution_id = ? AND status <> 'SENT'""", providerMessageId, taskExecutionId);
    }

    /**
     * The provider refused this try. That only proves nothing was sent if no other try used the
     * same key: not an earlier one (firstUse), and not a newer one by another worker (tries).
     */
    public void markRefused(long taskExecutionId, Reservation.Send send) {
        if (send.firstUse()) {
            jdbc.update("""
                    UPDATE email_deliveries SET status = 'NOT_SENT'
                    WHERE task_execution_id = ? AND status = 'IN_FLIGHT' AND tries = ?""", taskExecutionId, send.tries());
        }
    }
}
