package com.orchestrix.workflow.domain;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowDefinitionRepository extends JpaRepository<WorkflowDefinition, Long> {

    /** Every lookup is scoped by workspace: an id from another workspace behaves like a missing id. */
    Optional<WorkflowDefinition> findByIdAndWorkspaceId(Long id, Long workspaceId);

    List<WorkflowDefinition> findByWorkspaceIdOrderByUpdatedAtDesc(Long workspaceId);

    boolean existsByWorkspaceIdAndName(Long workspaceId, String name);

    /** Row lock that serializes version creation/publishing for one workflow. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from WorkflowDefinition w where w.id = :id and w.workspaceId = :workspaceId")
    Optional<WorkflowDefinition> lockByIdAndWorkspaceId(@Param("id") Long id, @Param("workspaceId") Long workspaceId);
}
