package com.orchestrix.audit;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditEventRepository extends JpaRepository<AuditEvent, Long> {

    List<AuditEvent> findByExecutionIdOrderByIdAsc(Long executionId);

    long countByExecutionIdAndAction(Long executionId, String action);
}
