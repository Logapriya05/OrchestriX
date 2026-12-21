package com.orchestrix.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orchestrix.execution.engine.TaskWorker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 */
@Component
@ConditionalOnProperty(name = "orchestrix.kafka.enabled", havingValue = "true")
public class TaskEventConsumer {

    static final String CONSUMER = "task-ready-runner";
    private static final Logger log = LoggerFactory.getLogger(TaskEventConsumer.class);

    private final TaskWorker worker;
    private final ObjectMapper mapper;

    public TaskEventConsumer(TaskWorker worker, ObjectMapper mapper) {
        this.worker = worker;
        this.mapper = mapper;
    }

    @KafkaListener(topics = "${orchestrix.kafka.topic}", groupId = "orchestrix-workers")
    public void onEvent(String message) {
        JsonNode event;
        try {
            event = mapper.readTree(message);
        } catch (Exception e) {
            log.warn("Skipping unreadable event");
            return;
        }
        boolean taskBecameReady = "TASK".equals(event.path("aggregateType").asText())
                && "READY".equals(event.path("data").path("status").asText());
        if (!taskBecameReady || !event.path("eventId").canConvertToLong()) {
            return; // other events are for audit consumers, not workers
        }
        worker.runTaskForEvent(CONSUMER, event.path("eventId").asLong(), event.path("eventType").asText(),
                event.path("resourceId").asLong());
    }
}
