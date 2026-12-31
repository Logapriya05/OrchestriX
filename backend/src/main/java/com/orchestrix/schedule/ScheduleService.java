package com.orchestrix.schedule;

import com.orchestrix.audit.Actor;
import com.orchestrix.audit.EventRecorder;
import com.orchestrix.common.api.ApiException;
import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.schedule.ScheduleDtos.CreateScheduleRequest;
import com.orchestrix.schedule.ScheduleDtos.ScheduleDto;
import com.orchestrix.schedule.ScheduleDtos.UpdateScheduleRequest;
import com.orchestrix.workflow.domain.VersionStatus;
import com.orchestrix.workflow.domain.WorkflowDefinition;
import com.orchestrix.workflow.domain.WorkflowDefinitionRepository;
import com.orchestrix.workflow.domain.WorkflowVersionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Create, list, change and delete cron schedules. Firing them is ScheduleJob's work. */
@Service
public class ScheduleService {

    private final WorkflowScheduleRepository schedules;
    private final WorkflowDefinitionRepository workflows;
    private final WorkflowVersionRepository versions;
    private final EventRecorder events;
    private final Clock clock;
    private final int maxPerWorkspace;

    public ScheduleService(WorkflowScheduleRepository schedules, WorkflowDefinitionRepository workflows,
                           WorkflowVersionRepository versions, EventRecorder events, Clock clock,
                           OrchestrixProperties properties) {
        this.schedules = schedules;
        this.workflows = workflows;
        this.versions = versions;
        this.events = events;
        this.clock = clock;
        this.maxPerWorkspace = properties.schedules().maxPerWorkspace();
    }

    @Transactional
    public ScheduleDto create(WorkspaceContext ctx, CreateScheduleRequest request) {
        WorkflowDefinition workflow = workflows.findByIdAndWorkspaceId(request.workflowId(), ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Workflow " + request.workflowId()));
        if (versions.findByWorkflowIdAndStatus(workflow.getId(), VersionStatus.PUBLISHED).isEmpty()) {
            throw ApiException.conflict("Workflow has no published version");
        }
        // Two simultaneous requests could pass this by one; it is a guard against runaway use, not a quota.
        if (schedules.countByWorkspaceId(ctx.workspaceId()) >= maxPerWorkspace) {
            throw ApiException.conflict("This workspace already has the maximum of " + maxPerWorkspace + " schedules");
        }
        Instant now = clock.instant();
        String cron = request.cron().trim();
        String timezone = request.timezone().trim();
        WorkflowSchedule schedule = schedules.save(new WorkflowSchedule(ctx.workspaceId(), workflow.getId(), cron,
                timezone, firstFire(cron, timezone, now), ctx.userId(), now));
        audit(ctx, schedule, "SCHEDULE_CREATED");
        return toDto(schedule, workflow.getName());
    }

    @Transactional(readOnly = true)
    public List<ScheduleDto> list(WorkspaceContext ctx) {
        List<WorkflowSchedule> found = schedules.findByWorkspaceIdOrderByIdDesc(ctx.workspaceId());
        Map<Long, String> names = workflows.findAllById(found.stream().map(WorkflowSchedule::getWorkflowId).distinct().toList())
                .stream().collect(Collectors.toMap(WorkflowDefinition::getId, WorkflowDefinition::getName));
        return found.stream().map(s -> toDto(s, names.get(s.getWorkflowId()))).toList();
    }

    /** Any change restarts the schedule from now, so re-enabling never fires for the time it was off. */
    @Transactional
    public ScheduleDto update(WorkspaceContext ctx, Long scheduleId, UpdateScheduleRequest request) {
        WorkflowSchedule schedule = lockEditable(ctx, scheduleId);
        String cron = request.cron() == null ? schedule.getCronExpression() : request.cron().trim();
        String timezone = request.timezone() == null ? schedule.getTimezone() : request.timezone().trim();
        boolean enabled = request.enabled() == null ? schedule.isEnabled() : request.enabled();
        Instant now = clock.instant();
        Instant next = firstFire(cron, timezone, now); // also validates the settings of a disabled schedule
        if (enabled) {
            schedule.enable(cron, timezone, next, now);
        } else {
            schedule.disable(cron, timezone, now);
        }
        schedule.changedBy(ctx.userId());
        audit(ctx, schedule, "SCHEDULE_UPDATED");
        return toDto(schedule, workflows.findById(schedule.getWorkflowId()).map(WorkflowDefinition::getName).orElse(null));
    }

    /** Runs the schedule already started are kept. */
    @Transactional
    public void delete(WorkspaceContext ctx, Long scheduleId) {
        WorkflowSchedule schedule = lockEditable(ctx, scheduleId);
        audit(ctx, schedule, "SCHEDULE_DELETED");
        schedules.delete(schedule);
    }

    private WorkflowSchedule lockEditable(WorkspaceContext ctx, Long scheduleId) {
        WorkflowSchedule schedule = schedules.lockByIdAndWorkspaceId(scheduleId, ctx.workspaceId())
                .orElseThrow(() -> ApiException.notFound("Schedule " + scheduleId));
        if (!schedule.getCreatedBy().equals(ctx.userId()) && !ctx.hasRole(WorkspaceRole.OPERATOR)) {
            throw ApiException.forbidden("Only the creator or an operator can change this schedule");
        }
        return schedule;
    }

    private static Instant firstFire(String cron, String timezone, Instant now) {
        try {
            return CronSchedule.parse(cron, timezone).nextAfter(now)
                    .orElseThrow(() -> new IllegalArgumentException("Cron expression '" + cron + "' never fires"));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private void audit(WorkspaceContext ctx, WorkflowSchedule schedule, String action) {
        events.audit(ctx.workspaceId(), Actor.user(ctx.userId()), action, "SCHEDULE", schedule.getId(), null,
                Map.of("workflowId", schedule.getWorkflowId(), "cron", schedule.getCronExpression(),
                        "timezone", schedule.getTimezone(), "enabled", schedule.isEnabled()));
    }

    private static ScheduleDto toDto(WorkflowSchedule s, String workflowName) {
        return new ScheduleDto(s.getId(), s.getWorkflowId(), workflowName, s.getCronExpression(), s.getTimezone(),
                s.isEnabled(), s.getNextFireAt(), s.getLastFiredAt(), s.getLastError(), s.getCreatedBy(), s.getCreatedAt());
    }
}
