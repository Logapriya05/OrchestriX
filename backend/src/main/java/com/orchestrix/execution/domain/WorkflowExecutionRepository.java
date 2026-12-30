package com.orchestrix.execution.domain;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowExecutionRepository extends JpaRepository<WorkflowExecution, Long> {

    Optional<WorkflowExecution> findByIdAndWorkspaceId(Long id, Long workspaceId);

    boolean existsByScheduleIdAndScheduledFor(Long scheduleId, Instant scheduledFor);

    boolean existsByIdAndWorkspaceId(Long id, Long workspaceId);

    Optional<WorkflowExecution> findByWorkspaceIdAndIdempotencyKey(Long workspaceId, String idempotencyKey);

    List<WorkflowExecution> findByWorkflowIdAndWorkspaceIdOrderByIdDesc(Long workflowId, Long workspaceId, Pageable page);

    List<WorkflowExecution> findByWorkspaceIdAndStatusInOrderByIdDesc(Long workspaceId,
                                                                      Collection<ExecutionStatus> statuses, Pageable page);

    @Query("select e.id from WorkflowExecution e where e.status in :statuses and e.deadlineAt <= :now"
            + " order by e.deadlineAt, e.id")
    List<Long> findIdsPastDeadline(@Param("statuses") Collection<ExecutionStatus> statuses, @Param("now") Instant now,
                                   Pageable page);

    /**
     * SELECT ... FOR UPDATE on the execution row. Every operation that changes the tasks of an
     * execution (complete, fail, approve, cancel, retry, lease recovery) takes this lock first,
     * so those operations run one at a time per execution. Without it, two workers finishing two
     * prerequisites at the same moment could each miss the other's commit and never unblock the
     * dependent task.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from WorkflowExecution e where e.id = :id")
    Optional<WorkflowExecution> lockById(@Param("id") Long id);
}
