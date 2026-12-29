package com.orchestrix.execution.domain;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskExecutionRepository extends JpaRepository<TaskExecution, Long> {

    List<TaskExecution> findByExecutionIdOrderByIdAsc(Long executionId);

    long countByExecutionIdAndStatus(Long executionId, TaskStatus status);

    /**
     * Locks the run's tasks that are in one of these statuses, in id order. The caller must already hold the
     * run lock. A claim does not take the run lock, so it may have one of these rows right now: PostgreSQL then
     * waits for that claim to end and checks the status again on the current row, so a task that became RUNNING
     * is left out. Claims that come later skip the locked rows (SKIP LOCKED).
     *
     * Hibernate sends FOR NO KEY UPDATE on PostgreSQL. RUNNING tasks should not be asked for: locking them
     * would make their workers' lease renewals wait.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TaskExecution t where t.executionId = :executionId and t.status in :statuses order by t.id")
    List<TaskExecution> lockByExecutionIdAndStatusIn(@Param("executionId") Long executionId,
                                                     @Param("statuses") Collection<TaskStatus> statuses);

    /** Scalar query: does not load the entity, so a later load after taking the execution lock is fresh. */
    @Query("select t.executionId from TaskExecution t where t.id = :id")
    Optional<Long> findExecutionIdById(@Param("id") Long id);
}
