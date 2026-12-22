package com.orchestrix.execution.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ApprovalRequestRepository extends JpaRepository<ApprovalRequest, Long> {

    List<ApprovalRequest> findByExecutionIdOrderByIdAsc(Long executionId);

    List<ApprovalRequest> findByExecutionIdAndStatus(Long executionId, ApprovalRequest.Status status);

    @Query("select a.executionId from ApprovalRequest a where a.id = :id and a.workspaceId = :workspaceId")
    Optional<Long> findExecutionId(@Param("id") Long id, @Param("workspaceId") Long workspaceId);

    /** Scalar query, like findExecutionId: the entity is loaded only after the execution lock is held. */
    @Query("select a.executionId from ApprovalRequest a where a.id = :id")
    Optional<Long> findExecutionIdById(@Param("id") Long id);

    @Query("select a.id from ApprovalRequest a where a.status = com.orchestrix.execution.domain.ApprovalRequest$Status.PENDING"
            + " and a.expiresAt <= :now order by a.expiresAt, a.id")
    List<Long> findIdsPastExpiry(@Param("now") Instant now, Pageable page);
}
