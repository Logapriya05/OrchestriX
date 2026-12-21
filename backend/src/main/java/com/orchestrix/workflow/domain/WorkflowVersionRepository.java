package com.orchestrix.workflow.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkflowVersionRepository extends JpaRepository<WorkflowVersion, Long> {

    List<WorkflowVersion> findByWorkflowIdOrderByVersionNumberDesc(Long workflowId);

    Optional<WorkflowVersion> findFirstByWorkflowIdOrderByVersionNumberDesc(Long workflowId);

    Optional<WorkflowVersion> findByWorkflowIdAndVersionNumber(Long workflowId, int versionNumber);

    Optional<WorkflowVersion> findByWorkflowIdAndStatus(Long workflowId, VersionStatus status);
}
