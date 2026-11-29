package io.github.luc1ferxx.foodbank.fulfilment;


import io.github.luc1ferxx.foodbank.KafkaConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


@Configuration
public class FulfilmentKafkaConfig {

    /**
     * Delivery events. Same partition count as the order topic: consumers of this topic use the shared
     * orderEventKafkaListenerContainerFactory, whose dead-letter recoverer writes a failed record to the same
     * partition number of the order DLT.
     */
    @Bean
    @ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = true)
    NewTopic deliveryEventsTopic(
            @Value("${app.fulfilment.delivery-topic:delivery-events}") String topicName,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") short replicas
    ) {
        return KafkaConfig.topic(topicName, partitions, replicas);
    }


    /**
     * Merchant events (merchant.order_received), same partition count as the order topic for the same reason.
     */
    @Bean
    @ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = true)
    NewTopic merchantEventsTopic(
            @Value("${app.fulfilment.merchant-topic:merchant-events}") String topicName,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") short replicas
    ) {
        return KafkaConfig.topic(topicName, partitions, replicas);
    }
}
