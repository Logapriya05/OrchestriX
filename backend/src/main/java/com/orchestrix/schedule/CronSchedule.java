package com.orchestrix.schedule;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;
import org.springframework.scheduling.support.CronExpression;

/**
 * A five-field cron expression (minute hour day-of-month month day-of-week) in a time zone.
 *
 * Spring's CronExpression has a sixth field for seconds. It is fixed to 0 here, so a schedule can
 * fire at most once a minute. Fire times are computed in the zone, so "0 9 * * *" stays at 09:00
 * local time when daylight saving time changes.
 */
public record CronSchedule(CronExpression expression, ZoneId zone) {

    /** Throws IllegalArgumentException with a message that is safe to show to the user. */
    public static CronSchedule parse(String cron, String timezone) {
        String trimmed = cron.trim();
        if (trimmed.split("\\s+").length != 5) {
            throw new IllegalArgumentException(
                    "Cron expression needs five fields: minute hour day-of-month month day-of-week, e.g. '0 9 * * 1-5'");
        }
        ZoneId zone;
        try {
            zone = ZoneId.of(timezone.trim());
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Unknown time zone '" + timezone + "'; use a name such as Asia/Kolkata or UTC");
        }
        try {
            return new CronSchedule(CronExpression.parse("0 " + trimmed), zone);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid cron expression '" + trimmed + "'");
        }
    }

    /** The first fire time strictly after the given moment; empty if there is none (e.g. 31 February). */
    public Optional<Instant> nextAfter(Instant moment) {
        ZonedDateTime next = expression.next(moment.atZone(zone));
        return Optional.ofNullable(next).map(ZonedDateTime::toInstant);
    }
}
