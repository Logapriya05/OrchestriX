package com.orchestrix.schedule;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;

public final class ScheduleDtos {

    private ScheduleDtos() {
    }

    public record CreateScheduleRequest(@NotNull Long workflowId, @NotBlank @Size(max = 100) String cron,
                                        @NotBlank @Size(max = 64) String timezone) {
    }

    /** Fields left out (null) keep their value. */
    public record UpdateScheduleRequest(@Size(max = 100) String cron, @Size(max = 64) String timezone, Boolean enabled) {
    }

    public record ScheduleDto(Long id, Long workflowId, String workflowName, String cron, String timezone,
                              boolean enabled, Instant nextFireAt, Instant lastFiredAt, String lastError,
                              Long createdBy, Instant createdAt) {
    }
}
