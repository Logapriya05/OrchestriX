package com.orchestrix.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.audit.AuditEvent;
import com.orchestrix.execution.ExecutionDtos.AttemptDto;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rebuilds every attempt of every task from a run's audit events. The task row only holds the latest
 * error; the audit trail already records each start and each end in the same transaction as the
 * change itself, so a second table would only repeat it.
 */
final class AttemptHistory {

    private static final Set<String> ENDS = Set.of("TASK_SUCCEEDED", "TASK_RETRY_SCHEDULED", "TASK_FAILED",
            "TASK_LEASE_EXPIRED", "TASK_TIMED_OUT", "TASK_OUTCOME_UNKNOWN");

    private AttemptHistory() {
    }

    /** Attempts by task id, oldest first. */
    static Map<Long, List<AttemptDto>> from(List<AuditEvent> events, ObjectMapper mapper) {
        Map<Long, List<AttemptDto>> byTask = new HashMap<>();
        for (AuditEvent event : events) {
            if (!"TASK".equals(event.getResourceType())) {
                continue;
            }
            if ("TASK_STARTED".equals(event.getAction())) {
                byTask.computeIfAbsent(event.getResourceId(), id -> new ArrayList<>())
                        .add(new AttemptDto(details(event, mapper).path("attempt").asInt(), event.getActorLabel(),
                                event.getCreatedAt(), null, "RUNNING", null, null));
            } else if (ENDS.contains(event.getAction())) {
                List<AttemptDto> attempts = byTask.get(event.getResourceId());
                if (attempts == null) {
                    continue;
                }
                AttemptDto open = attempts.removeLast();
                JsonNode details = details(event, mapper);
                attempts.add(new AttemptDto(open.number(), open.worker(), open.startedAt(), event.getCreatedAt(),
                        event.getAction().substring("TASK_".length()), text(details, "errorCategory"), text(details, "error")));
            }
        }
        return byTask;
    }

    private static JsonNode details(AuditEvent event, ObjectMapper mapper) {
        try {
            return mapper.readTree(event.getMetadata() == null ? "{}" : event.getMetadata());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText(null);
    }
}
