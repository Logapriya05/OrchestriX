package com.orchestrix.workflow.domain;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowDefinitionRepository extends JpaRepository<WorkflowDefinition, Long> {

    /** Every lookup is scoped by workspace: an id from another workspace behaves like a missing id. */
    Optional<WorkflowDefinition> findByIdAndWorkspaceId(Long id, Long workspaceId);

    /**
     * The workflow list in one query, however many workflows there are. Looking up the versions per
     * workflow instead would cost two more queries for each row. The id breaks ties between equal
     * update times; without it a workflow could appear on two pages, or on none.
     */
    @Query(value = """
            select new com.orchestrix.workflow.domain.WorkflowListRow(w,
                (select max(v.versionNumber) from WorkflowVersion v where v.workflowId = w.id),
                (select p.versionNumber from WorkflowVersion p where p.workflowId = w.id and p.status = PUBLISHED))
            from WorkflowDefinition w
            where w.workspaceId = :workspaceId
            order by w.updatedAt desc, w.id desc""",
            countQuery = "select count(w) from WorkflowDefinition w where w.workspaceId = :workspaceId")
    Page<WorkflowListRow> findListRows(@Param("workspaceId") Long workspaceId, Pageable page);

    boolean existsByWorkspaceIdAndName(Long workspaceId, String name);

    /** Row lock that serializes version creation/publishing for one workflow. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from WorkflowDefinition w where w.id = :id and w.workspaceId = :workspaceId")
    Optional<WorkflowDefinition> lockByIdAndWorkspaceId(@Param("id") Long id, @Param("workspaceId") Long workspaceId);
}
