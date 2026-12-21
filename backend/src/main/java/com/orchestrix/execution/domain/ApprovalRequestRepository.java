package com.orchestrix.execution.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ApprovalRequestRepository extends JpaRepository<ApprovalRequest, Long> {

    List<ApprovalRequest> findByExecutionIdOrderByIdAsc(Long executionId);

    List<ApprovalRequest> findByExecutionIdAndStatus(Long executionId, ApprovalRequest.Status status);

    @Query("select a.executionId from ApprovalRequest a where a.id = :id and a.workspaceId = :workspaceId")
    Optional<Long> findExecutionId(@Param("id") Long id, @Param("workspaceId") Long workspaceId);
}
