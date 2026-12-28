package com.orchestrix.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.execution.engine.TaskWorker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka worker path: when an event says a task became READY, try to claim and run that task
 * right away instead of waiting for the next poll.
 *
 * The event is only a hint. The claim is the same atomic SQL as the poller's, so if the poller
 * (or another consumer) got there first, nothing happens. Duplicates are dropped by the inbox
 * before any work. If this consumer records the event and then crashes before claiming, the
 * poller still picks the task up, because PostgreSQL, not Kafka, holds the truth.
 *
 * An event it cannot read, or that keeps failing, goes to the dead-letter topic (KafkaConfig).
 *
 * It runs tasks, so it needs both settings: an API-only node must not start it, or join its consumer
 * group and hold partitions that worker nodes should read.
 */
@Component
@ConditionalOnProperty(name = {"orchestrix.kafka.enabled", "orchestrix.worker.enabled"}, havingValue = "true")
public class TaskEventConsumer {

    static final String GROUP = "orchestrix-workers";
    static final String CONSUMER = "task-ready-runner";

    private final TaskWorker worker;
    private final ObjectMapper mapper;

    public TaskEventConsumer(TaskWorker worker, ObjectMapper mapper) {
        this.worker = worker;
        this.mapper = mapper;
    }

    @KafkaListener(topics = "${orchestrix.kafka.topic}", groupId = GROUP)
    public void onEvent(String message) {
        JsonNode event = parse(message);
        boolean taskBecameReady = "TASK".equals(event.path("aggregateType").asText())
                && "READY".equals(event.path("data").path("status").asText());
        if (!taskBecameReady) {
            return; // other events are for audit consumers, not workers
        }
        if (!event.path("resourceId").canConvertToLong()) {
            throw new InvalidEventException("A READY event needs a numeric resourceId");
        }
        worker.runTaskForEvent(CONSUMER, event.path("eventId").asLong(), event.path("eventType").asText(),
                event.path("resourceId").asLong());
    }

    private JsonNode parse(String message) {
        JsonNode event;
        try {
            event = mapper.readTree(message);
        } catch (JsonProcessingException e) {
            throw new InvalidEventException("Event is not JSON");
        }
        if (event == null || !event.isObject() || !event.path("eventId").canConvertToLong()
                || !event.path("eventType").isTextual() || !event.path("aggregateType").isTextual()) {
            throw new InvalidEventException("Event needs a numeric eventId, an eventType and an aggregateType");
        }
        // Events written before the field existed have the same format as version 1.
        int version = event.path("schemaVersion").asInt(OutboxPublisher.EVENT_SCHEMA_VERSION);
        if (version != OutboxPublisher.EVENT_SCHEMA_VERSION) {
            throw new InvalidEventException("Unsupported event schemaVersion " + version);
        }
        return event;
    }
}
