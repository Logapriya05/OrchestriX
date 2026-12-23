package com.orchestrix.events;

import com.orchestrix.common.config.OrchestrixProperties;
import com.orchestrix.common.observability.OrchestrixMetrics;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Measures how far the task consumer is behind by asking the broker. The Kafka client has a lag
 * metric too, but it comes from the consumer itself and goes silent exactly when the consumer is dead.
 */
@Component
@ConditionalOnProperty(name = "orchestrix.kafka.enabled", havingValue = "true")
public class ConsumerLag {

    private static final Logger log = LoggerFactory.getLogger(ConsumerLag.class);
    private static final long TIMEOUT_SECONDS = 5;

    private final Admin admin;
    private final String topic;
    private final int partitions;
    private volatile double lag = Double.NaN;

    public ConsumerLag(KafkaAdmin kafka, OrchestrixProperties properties, OrchestrixMetrics metrics) {
        this.admin = Admin.create(kafka.getConfigurationProperties());
        this.topic = properties.kafka().topic();
        this.partitions = properties.kafka().partitions();
        metrics.consumerLag(() -> lag);
    }

    @Scheduled(fixedDelayString = "${orchestrix.kafka.lag-interval-ms}")
    public void refresh() {
        try {
            lag = measure();
        } catch (ExecutionException | TimeoutException e) {
            lag = Double.NaN; // unknown, not zero
            log.warn("Could not read the consumer lag: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long measure() throws ExecutionException, InterruptedException, TimeoutException {
        var topicPartitions = IntStream.range(0, partitions).mapToObj(p -> new TopicPartition(topic, p))
                .collect(Collectors.toMap(Function.identity(), p -> OffsetSpec.latest()));
        Map<TopicPartition, ListOffsetsResultInfo> ends = admin.listOffsets(topicPartitions).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        topicPartitions.replaceAll((p, latest) -> OffsetSpec.earliest());
        Map<TopicPartition, ListOffsetsResultInfo> starts = admin.listOffsets(topicPartitions).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Map<TopicPartition, OffsetAndMetadata> handled = admin.listConsumerGroupOffsets(TaskEventConsumer.GROUP)
                .partitionsToOffsetAndMetadata().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        long total = 0;
        for (TopicPartition partition : topicPartitions.keySet()) {
            OffsetAndMetadata committed = handled.get(partition);
            // Messages Kafka has already deleted cannot be handled any more, so they do not count.
            long from = Math.max(committed == null ? 0 : committed.offset(), starts.get(partition).offset());
            total += Math.max(0, ends.get(partition).offset() - from);
        }
        return total;
    }

    @PreDestroy
    void close() {
        admin.close(Duration.ofSeconds(1));
    }
}
