package com.orchestrix.schedule;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** Every change happens under a row lock (see WorkflowScheduleRepository), so there is no @Version column. */
@Entity
@Table(name = "workflow_schedules")
public class WorkflowSchedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "workspace_id", nullable = false, updatable = false)
    private Long workspaceId;

    @Column(name = "workflow_id", nullable = false, updatable = false)
    private Long workflowId;

    @Column(name = "cron_expression", nullable = false)
    private String cronExpression;

    @Column(nullable = false)
    private String timezone;

    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "next_fire_at")
    private Instant nextFireAt;

    @Column(name = "last_fired_at")
    private Instant lastFiredAt;

    /** Why the latest fire time did not start a run; null when it did. */
    @Column(name = "last_error")
    private String lastError;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Who last changed the time, the time zone or on/off; null when nobody did since it was created. */
    @Column(name = "updated_by")
    private Long updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected WorkflowSchedule() {
    }

    public WorkflowSchedule(Long workspaceId, Long workflowId, String cronExpression, String timezone,
                            Instant nextFireAt, Long createdBy, Instant now) {
        this.workspaceId = workspaceId;
        this.workflowId = workflowId;
        this.createdBy = createdBy;
        this.createdAt = now;
        enable(cronExpression, timezone, nextFireAt, now);
    }

    public final void enable(String cron, String zone, Instant nextFire, Instant now) {
        cronExpression = cron;
        timezone = zone;
        nextFireAt = nextFire;
        enabled = true;
        lastError = null;
        updatedAt = now;
    }

    /** Disabled schedules keep their settings but have no next fire time. */
    public void disable(String cron, String zone, Instant now) {
        cronExpression = cron;
        timezone = zone;
        nextFireAt = null;
        enabled = false;
        updatedAt = now;
    }

    public void changedBy(Long userId) {
        updatedBy = userId;
    }

    public void fired(Instant now) {
        lastFiredAt = now;
        lastError = null;
    }

    public void failed(String error) {
        lastError = error.length() <= 1000 ? error : error.substring(0, 1000);
    }

    /** Moves on to the next fire time; a schedule without one is finished and disables itself. */
    public void advanceTo(Instant nextFire) {
        nextFireAt = nextFire;
        if (nextFire == null) {
            enabled = false;
        }
    }

    public Long getId() {
        return id;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public Long getWorkflowId() {
        return workflowId;
    }

    public String getCronExpression() {
        return cronExpression;
    }

    public String getTimezone() {
        return timezone;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Instant getNextFireAt() {
        return nextFireAt;
    }

    public Instant getLastFiredAt() {
        return lastFiredAt;
    }

    public String getLastError() {
        return lastError;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Long getUpdatedBy() {
        return updatedBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
