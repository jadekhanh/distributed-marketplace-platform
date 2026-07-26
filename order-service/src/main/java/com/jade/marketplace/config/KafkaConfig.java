package com.jade.marketplace.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.lang.NonNull;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.config.KafkaDlqListenerFactory;

/**
 * Kafka configuration
 * Kafka topics are event channels. Different services can publish to and
 * consume from topics asynchronously
 */
@Configuration
public class KafkaConfig {

    /**
     * Topic published when a buyer places an order
     */
    @Bean
    public NewTopic orderPlacedTopic() {
        // starts building a topic with the order-placed constant name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.ORDER_PLACED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when inventory has been successfully reserved
     */
    @Bean
    public NewTopic inventoryReservedTopic() {
        // starts building a topic with the inventory-reserved name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.INVENTORY_RESERVED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when inventory reservation fails
     */
    @Bean
    public NewTopic inventoryReservationFailedTopic() {
        // starts building a topic with the inventory-reservation-failed name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.INVENTORY_RESERVATION_FAILED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when payment has been processed
     */
    @Bean
    public NewTopic paymentProcessedTopic() {
        // starts building a topic with the payment-processed name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.PAYMENT_PROCESSED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when payment fails
     */
    @Bean
    public NewTopic paymentFailedTopic() {
        // starts building a topic with the payment-failed name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.PAYMENT_FAILED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when an order is cancelled
     */
    @Bean
    public NewTopic orderCancelledTopic() {
        // starts building a topic with the order-cancelled name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.ORDER_CANCELLED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when an order reaches CONFIRMED status
     */
    @Bean
    public NewTopic orderConfirmedTopic() {
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.ORDER_CONFIRMED);
        builder = builder.partitions(3);
        builder = builder.replicas(1);
        return builder.build();
    }

    @Bean
    public NewTopic orderShippedTopic() {
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.ORDER_SHIPPED);
        builder = builder.partitions(3);
        builder = builder.replicas(1);
        return builder.build();
    }

    @Bean
    public NewTopic orderDeliveredTopic() {
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.ORDER_DELIVERED);
        builder = builder.partitions(3);
        builder = builder.replicas(1);
        return builder.build();
    }

    /**
     * Topic published when a product is updated in catalog-service
     */
    @Bean
    public NewTopic productUpdatedTopic() {
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.PRODUCT_UPDATED);
        builder = builder.partitions(3);
        builder = builder.replicas(1);
        return builder.build();
    }

    /**
     * Topic published when a review is created
     */
    @Bean
    public NewTopic reviewAddedTopic() {
        // starts building a topic with the review-added name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.REVIEW_ADDED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Topic published when a notification is created
     */
    @Bean
    public NewTopic notificationCreatedTopic() {
        // starts building a topic with the notification-created name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.NOTIFICATION_CREATED);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Dead-letter topic for failed events that cannot be processed successfully
     */
    @Bean
    public NewTopic deadLetterTopic() {
        // starts building a topic with the dead-letter name
        TopicBuilder builder = TopicBuilder.name(KafkaTopics.DEAD_LETTER);
        // splits the topic into 3 partitions for parallel consumer scaling
        builder = builder.partitions(3);
        // configures single-replica storage for each partition
        builder = builder.replicas(1);
        // builds and returns the new topic instance
        return builder.build();
    }

    /**
     * Configures Kafka listener error handling with retries and dead-letter queue
     * routing
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
            @NonNull ConsumerFactory<String, Object> consumerFactory,
            @NonNull KafkaTemplate<String, Object> kafkaTemplate) {
        return KafkaDlqListenerFactory.create(consumerFactory, kafkaTemplate);
    }
}
