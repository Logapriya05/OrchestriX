package com.orchestrix.ai.proposal;

import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface AiRequestLogRepository extends JpaRepository<AiRequestLog, Long> {

    /** Includes PENDING rows: a call that is still running counts at its highest price. */
    @Query("SELECT COALESCE(SUM(r.estimatedCost), 0) FROM AiRequestLog r WHERE r.workspaceId = :workspaceId AND r.createdAt >= :since")
    BigDecimal costSince(Long workspaceId, Instant since);

    @Query("SELECT COALESCE(SUM(r.estimatedCost), 0) FROM AiRequestLog r WHERE r.workspaceId = :workspaceId "
            + "AND r.createdAt >= :since AND r.status = 'PENDING'")
    BigDecimal pendingCostSince(Long workspaceId, Instant since);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM AiRequestLog r WHERE r.id = :id")
    Optional<AiRequestLog> lockById(Long id);
}
