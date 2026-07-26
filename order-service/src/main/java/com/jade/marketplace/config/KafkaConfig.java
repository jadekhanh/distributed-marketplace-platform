package com.jade.marketplace.config;

import java.util.Objects;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.lang.NonNull;
import org.springframework.util.backoff.FixedBackOff;

import com.jade.marketplace.shared.kafka.KafkaTopics;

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
     *
     * Flow:
     * Consumer throws an error
     * Spring retries the message a few times
     * If it still fails, message is sent to marketplace-dlq
     * 
     * Flow:
     * Kafka topic -> Listener container -> @KafkaListener method -> success -> done
     * if success -> done
     * if error -> DefaultErrorHandler -> retries 2x with 1 second delay ->
     * DeadLetterPublishingRecoverer -> DLQ
     * 
     * Note:
     * Consumer factory = Spring object that knows how to create Kafka consumers
     * Listener container factory = what Kafka uses to start and
     * manage @KafkaListener methods. It polls Kafka for messages, calls listener
     * method for each message, handles concurrency, applies error handling
     * ConcurrentKafkaListenerContainerFactory = means multiple listeners can run in
     * parallel
     * Recover = answers how to handle errors and retries
     * DeadLetterPublishingRecoverer = sends failed messages to a dead-letter topic
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
            // kafka consumer settings from spring
            @NonNull ConsumerFactory<String, Object> consumerFactory,
            // kafka producer used to send failed messages
            @NonNull KafkaTemplate<String, Object> kafkaTemplate) {

        // create the listener runner
        ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        // plug in consumer settings
        factory.setConsumerFactory(consumerFactory);
        // send failed messages to the dlq topic
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> new TopicPartition(KafkaTopics.DEAD_LETTER,
                        Objects.requireNonNull(record).partition()));
        // retry 2 times, wait 1 second between tries
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 2L));
        // use this error handling for all kafka listeners
        factory.setCommonErrorHandler(errorHandler);
        // give spring the finished factory
        return factory;
    }
}
