package com.orchestrix.schedule;

import com.orchestrix.common.limits.WorkspaceRateLimits;
import com.orchestrix.identity.WorkspaceContext;
import com.orchestrix.identity.security.CurrentWorkspace;
import com.orchestrix.schedule.ScheduleDtos.CreateScheduleRequest;
import com.orchestrix.schedule.ScheduleDtos.ScheduleDto;
import com.orchestrix.schedule.ScheduleDtos.UpdateScheduleRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/schedules")
public class ScheduleController {

    private final ScheduleService schedules;
    private final WorkspaceRateLimits rateLimits;

    public ScheduleController(ScheduleService schedules, WorkspaceRateLimits rateLimits) {
        this.rateLimits = rateLimits;
        this.schedules = schedules;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ScheduleDto create(@CurrentWorkspace WorkspaceContext ws, @Valid @RequestBody CreateScheduleRequest request) {
        rateLimits.otherChange(ws.workspaceId());
        return schedules.create(ws, request);
    }

    @GetMapping
    public List<ScheduleDto> list(@CurrentWorkspace WorkspaceContext ws) {
        return schedules.list(ws);
    }

    @PatchMapping("/{scheduleId}")
    public ScheduleDto update(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long scheduleId,
                              @Valid @RequestBody UpdateScheduleRequest request) {
        rateLimits.otherChange(ws.workspaceId());
        return schedules.update(ws, scheduleId, request);
    }

    @DeleteMapping("/{scheduleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@CurrentWorkspace WorkspaceContext ws, @PathVariable Long scheduleId) {
        rateLimits.otherChange(ws.workspaceId());
        schedules.delete(ws, scheduleId);
    }
}
