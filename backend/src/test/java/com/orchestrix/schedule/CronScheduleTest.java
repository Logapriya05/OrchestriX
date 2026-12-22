package com.orchestrix.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CronScheduleTest {

    private static Instant next(String cron, String zone, String after) {
        return CronSchedule.parse(cron, zone).nextAfter(Instant.parse(after)).orElseThrow();
    }

    @Test
    void firesOnTheMinuteStrictlyAfterTheGivenTime() {
        assertThat(next("*/5 * * * *", "UTC", "2026-01-01T10:02:30Z")).isEqualTo("2026-01-01T10:05:00Z");
        assertThat(next("*/5 * * * *", "UTC", "2026-01-01T10:05:00Z")).isEqualTo("2026-01-01T10:10:00Z");
    }

    @Test
    void fireTimesAreLocalToTheZone() {
        // 09:00 in India is 03:30 UTC. 2026-01-02 is a Friday, so the next weekday run is Monday.
        assertThat(next("0 9 * * 1-5", "Asia/Kolkata", "2026-01-02T03:30:00Z")).isEqualTo("2026-01-05T03:30:00Z");
    }

    @Test
    void localTimeStaysTheSameAcrossDaylightSaving() {
        // Berlin moves from UTC+1 to UTC+2 on 2026-03-29.
        assertThat(next("0 9 * * *", "Europe/Berlin", "2026-03-27T12:00:00Z")).isEqualTo("2026-03-28T08:00:00Z");
        assertThat(next("0 9 * * *", "Europe/Berlin", "2026-03-28T12:00:00Z")).isEqualTo("2026-03-29T07:00:00Z");
    }

    @Test
    void impossibleDateHasNoNextFire() {
        assertThat(CronSchedule.parse("0 0 31 2 *", "UTC").nextAfter(Instant.EPOCH)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "* * * *", "* * * * * *", "@daily", "61 * * * *", "a b c d e"})
    void rejectsAnythingButFiveValidFields(String cron) {
        assertThatThrownBy(() -> CronSchedule.parse(cron, "UTC")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnknownTimeZones() {
        assertThatThrownBy(() -> CronSchedule.parse("* * * * *", "Mars/Olympus"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("time zone");
    }
}
