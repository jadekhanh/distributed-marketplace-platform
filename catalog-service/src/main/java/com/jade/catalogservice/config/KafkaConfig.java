package com.jade.catalogservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.lang.NonNull;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.config.KafkaDlqListenerFactory;

@Configuration
@EnableKafka
public class KafkaConfig {

    @Bean
    public NewTopic productUpdatedTopic() {
        return TopicBuilder.name(KafkaTopics.PRODUCT_UPDATED).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic deadLetterTopic() {
        return TopicBuilder.name(KafkaTopics.DEAD_LETTER).partitions(3).replicas(1).build();
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
            @NonNull ConsumerFactory<String, Object> consumerFactory,
            @NonNull KafkaTemplate<String, Object> kafkaTemplate) {
        return KafkaDlqListenerFactory.create(consumerFactory, kafkaTemplate);
    }
}
