package com.orchestrix.events;

import com.orchestrix.common.config.OrchestrixProperties;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/** Only active with orchestrix.kafka.enabled=true; creates the event topic on startup. */
@Configuration
@ConditionalOnProperty(name = "orchestrix.kafka.enabled", havingValue = "true")
public class KafkaConfig {

    @Bean
    NewTopic eventsTopic(OrchestrixProperties properties) {
        // Keyed by execution id, so all events of one execution land on one partition, in order.
        return TopicBuilder.name(properties.kafka().topic()).partitions(properties.kafka().partitions()).replicas(1).build();
    }
}
