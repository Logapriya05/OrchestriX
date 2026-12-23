package com.orchestrix.events;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/** Only active with orchestrix.kafka.enabled=true; creates the event topic on startup. */
@Configuration
@ConditionalOnProperty(name = "orchestrix.kafka.enabled", havingValue = "true")
public class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    @Bean
    NewTopic eventsTopic(OrchestrixProperties properties) {
        // Keyed by execution id, so all events of one execution land on one partition, in order.
        return TopicBuilder.name(properties.kafka().topic()).partitions(properties.kafka().partitions()).replicas(1).build();
    }

    @Bean
    NewTopic deadLetterTopic(OrchestrixProperties properties) {
        // Same number of partitions, because a dead letter keeps its partition number.
        return TopicBuilder.name(deadLetterName(properties)).partitions(properties.kafka().partitions()).replicas(1).build();
    }

    static String deadLetterName(OrchestrixProperties properties) {
        return properties.kafka().topic() + ".dlt";
    }

    /**
     * Spring Boot applies this to every listener. A failed event is tried three more times, one second
     * apart, then moved to the dead-letter topic so it does not block its partition. A lost READY event
     * loses no work: the poller still finds the task in PostgreSQL.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka, OrchestrixProperties properties,
                                          OrchestrixMetrics metrics) {
        DeadLetterPublishingRecoverer publisher = new DeadLetterPublishingRecoverer(kafka,
                (record, error) -> new TopicPartition(deadLetterName(properties), record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler((record, error) -> {
            publisher.accept(record, error);
            metrics.eventDeadLettered();
            log.error("Event at {}-{}@{} went to the dead-letter topic", record.topic(), record.partition(), record.offset(), error);
        }, new FixedBackOff(1000, 3));
        handler.addNotRetryableExceptions(InvalidEventException.class);
        return handler;
    }
}
