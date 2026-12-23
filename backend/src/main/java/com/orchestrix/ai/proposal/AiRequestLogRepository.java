package com.orchestrix.ai.proposal;

import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface AiRequestLogRepository extends JpaRepository<AiRequestLog, Long> {

    @Query("SELECT COALESCE(SUM(r.estimatedCost), 0) FROM AiRequestLog r WHERE r.workspaceId = :workspaceId AND r.createdAt >= :since")
    BigDecimal costSince(Long workspaceId, Instant since);
}
