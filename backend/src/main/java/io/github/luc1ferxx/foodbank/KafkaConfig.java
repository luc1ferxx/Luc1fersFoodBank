package io.github.luc1ferxx.foodbank;


import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;


@Configuration
public class KafkaConfig {


    @Bean
    @ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = true)
    NewTopic orderEventsTopic(
            @Value("${app.kafka.order-topic}") String topicName,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") short replicas
    ) {
        return topic(topicName, partitions, replicas);
    }


    @Bean
    @ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = true)
    NewTopic orderEventsDeadLetterTopic(
            @Value("${app.kafka.order-dlt-topic}") String topicName,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") short replicas
    ) {
        return topic(topicName, partitions, replicas);
    }


    /**
     * Every topic the application creates. With 3 replicas or more a write needs 2 of them in sync: acks=all waits for
     * the in-sync replicas only, so under the broker default (1) an acknowledged record could sit on the leader alone.
     * KafkaAdmin sets it only on a topic it creates (docs/operations.md section 8).
     */
    public static NewTopic topic(String name, int partitions, short replicas) {
        return TopicBuilder.name(name)
                .partitions(partitions)
                .replicas(replicas)
                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, replicas >= 3 ? "2" : "1")
                .build();
    }
}
