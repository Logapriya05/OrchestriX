package com.orchestrix.ai.proposal;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowProposalRepository extends JpaRepository<WorkflowProposal, Long> {

    Optional<WorkflowProposal> findByIdAndWorkspaceId(Long id, Long workspaceId);

    List<WorkflowProposal> findByWorkspaceIdOrderByIdDesc(Long workspaceId, Pageable page);

    /** Locked so two users cannot accept the same proposal twice. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from WorkflowProposal p where p.id = :id and p.workspaceId = :workspaceId")
    Optional<WorkflowProposal> lockByIdAndWorkspaceId(@Param("id") Long id, @Param("workspaceId") Long workspaceId);
}
