package com.orchestrix.schedule;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowScheduleRepository extends JpaRepository<WorkflowSchedule, Long> {

    List<WorkflowSchedule> findByWorkspaceIdOrderByIdDesc(Long workspaceId);

    long countByWorkspaceId(Long workspaceId);

    /** User edits wait for the row lock, so an edit and a fire of the same schedule run one after the other. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from WorkflowSchedule s where s.id = :id and s.workspaceId = :workspaceId")
    Optional<WorkflowSchedule> lockByIdAndWorkspaceId(@Param("id") Long id, @Param("workspaceId") Long workspaceId);

    @Query("select s.id from WorkflowSchedule s where s.enabled = true and s.nextFireAt <= :now order by s.nextFireAt, s.id")
    List<Long> findDueIds(@Param("now") Instant now, Pageable page);

    /**
     * Claims one due schedule. SKIP LOCKED: if another node is firing it right now, this returns
     * empty instead of waiting. The conditions are re-checked, so a schedule that was already
     * fired or edited since findDueIds is not returned either.
     */
    @Query(value = """
            SELECT * FROM workflow_schedules
            WHERE id = :id AND enabled AND next_fire_at <= :now
            FOR UPDATE SKIP LOCKED""", nativeQuery = true)
    Optional<WorkflowSchedule> claimDue(@Param("id") Long id, @Param("now") Instant now);
}
