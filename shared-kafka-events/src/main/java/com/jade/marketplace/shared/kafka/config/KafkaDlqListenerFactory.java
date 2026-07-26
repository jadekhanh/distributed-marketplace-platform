package com.jade.marketplace.shared.kafka.config;

import java.util.Objects;

import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import com.jade.marketplace.shared.kafka.KafkaTopics;

/**
 * Shared Kafka listener factory with retry + dead-letter routing
 */
public final class KafkaDlqListenerFactory {

        private static final long RETRY_INTERVAL_MS = 1000L;
        private static final long MAX_RETRIES = 2L;

        private KafkaDlqListenerFactory() {
        }

        public static ConcurrentKafkaListenerContainerFactory<String, Object> create(
                        ConsumerFactory<String, Object> consumerFactory,
                        KafkaTemplate<String, Object> kafkaTemplate) {
                ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
                factory.setConsumerFactory(consumerFactory);
                DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                                (record, exception) -> new TopicPartition(KafkaTopics.DEAD_LETTER,
                                                Objects.requireNonNull(record).partition()));
                DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer,
                                new FixedBackOff(RETRY_INTERVAL_MS, MAX_RETRIES));
                factory.setCommonErrorHandler(errorHandler);
                return factory;
        }
}
