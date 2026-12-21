package com.orchestrix.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes the audit row and the outbox row for a change. MANDATORY propagation means it must be
 * called inside the transaction that makes the change, so the state change, its audit record
 * and its outbox event commit or roll back together.
 */
@Component
public class EventRecorder {

    private final AuditEventRepository audit;
    private final OutboxEventRepository outbox;
    private final ObjectMapper mapper;
    private final Clock clock;

    public EventRecorder(AuditEventRepository audit, OutboxEventRepository outbox, ObjectMapper mapper, Clock clock) {
        this.audit = audit;
        this.outbox = outbox;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Audit only (e.g. workflow edits that no consumer needs as an event). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void audit(Long workspaceId, Actor actor, String action, String resourceType, Long resourceId,
                      Long executionId, Map<String, ?> metadata) {
        audit.save(new AuditEvent(workspaceId, actor, action, resourceType, resourceId, executionId,
                toJson(metadata), clock.instant()));
    }

    /** Audit row plus an outbox event describing the same change. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Long workspaceId, Actor actor, String action, String resourceType, Long resourceId,
                       Long executionId, Map<String, ?> metadata) {
        audit(workspaceId, actor, action, resourceType, resourceId, executionId, metadata);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("workspaceId", workspaceId);
        payload.put("executionId", executionId);
        payload.put("resourceId", resourceId);
        payload.put("action", action);
        if (metadata != null) {
            payload.put("data", metadata);
        }
        outbox.save(new OutboxEvent(resourceType, resourceId, action, toJson(payload), clock.instant()));
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize event metadata", e);
        }
    }
}
