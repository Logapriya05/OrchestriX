package com.orchestrix.execution.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskExecutionRepository extends JpaRepository<TaskExecution, Long> {

    List<TaskExecution> findByExecutionIdOrderByIdAsc(Long executionId);

    /** Scalar query: does not load the entity, so a later load after taking the execution lock is fresh. */
    @Query("select t.executionId from TaskExecution t where t.id = :id")
    Optional<Long> findExecutionIdById(@Param("id") Long id);
}
