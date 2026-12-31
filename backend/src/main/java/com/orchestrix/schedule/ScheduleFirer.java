package com.orchestrix.schedule;

import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.execution.domain.WorkflowExecutionRepository;
import com.orchestrix.execution.engine.ExecutionEngine;
import com.orchestrix.identity.WorkspaceAccessService;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The two transactions behind one fire time. ScheduleJob decides which one runs. */
@Component
public class ScheduleFirer {

    private static final Logger log = LoggerFactory.getLogger(ScheduleFirer.class);

    private final WorkflowScheduleRepository schedules;
    private final WorkflowExecutionRepository executions;
    private final ExecutionEngine engine;
    private final WorkspaceAccessService access;
    private final EventRecorder events;
    private final Clock clock;

    public ScheduleFirer(WorkflowScheduleRepository schedules, WorkflowExecutionRepository executions,
                         ExecutionEngine engine, WorkspaceAccessService access, EventRecorder events, Clock clock) {
        this.executions = executions;
        this.schedules = schedules;
        this.engine = engine;
        this.access = access;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Starts the run and moves the schedule to its next fire time in ONE transaction: a crash
     * leaves either both or neither. Returns false if another node took the schedule or this time has already run.
     *
     * Missed fires: after downtime the overdue time fires once and the next one is computed from
     * now, so a schedule never replays every tick it missed.
     */
    @Transactional
    public boolean fire(Long scheduleId) {
        Instant now = clock.instant();
        WorkflowSchedule schedule = schedules.claimDue(scheduleId, now).orElse(null);
        if (schedule == null) {
            return false;
        }
        if (executions.existsByScheduleIdAndScheduledFor(scheduleId, schedule.getNextFireAt())) {
            // An edit on a node whose clock runs behind can bring back a time that has already fired. The database
            // refuses a second run for it, so without this the schedule would fail on every poll and never move on.
            log.warn("Schedule {} already ran for {}; moving on", scheduleId, schedule.getNextFireAt());
            advance(schedule, now);
            return false;
        }
        // The creator's role is read now, not when the schedule was made: access may have been removed.
        WorkspaceRole role = access.currentRole(schedule.getCreatedBy(), schedule.getWorkspaceId())
                .orElseThrow(() -> ApiException.forbidden("The schedule's creator no longer has access to this workspace"));
        engine.startScheduled(new WorkspaceContext(schedule.getWorkspaceId(), schedule.getCreatedBy(), role),
                schedule.getWorkflowId(), schedule.getId(), schedule.getNextFireAt(), schedule.getUpdatedBy());
        schedule.fired(now);
        advance(schedule, now);
        return true;
    }

    /**
     * Runs after fire() rolled back: stores why, and skips to the next fire time so a broken
     * schedule is tried once per fire time instead of on every poll.
     */
    @Transactional
    public boolean recordFailure(Long scheduleId, String reason) {
        Instant now = clock.instant();
        WorkflowSchedule schedule = schedules.claimDue(scheduleId, now).orElse(null);
        if (schedule == null) {
            return false;
        }
        events.audit(schedule.getWorkspaceId(), Actor.system("scheduler"), "SCHEDULE_FIRE_FAILED", "SCHEDULE",
                scheduleId, null, Map.of("scheduledFor", schedule.getNextFireAt().toString(), "error", reason));
        schedule.failed(reason);
        advance(schedule, now);
        return true;
    }

    private static void advance(WorkflowSchedule schedule, Instant now) {
        schedule.advanceTo(CronSchedule.parse(schedule.getCronExpression(), schedule.getTimezone())
                .nextAfter(now).orElse(null));
    }
}
