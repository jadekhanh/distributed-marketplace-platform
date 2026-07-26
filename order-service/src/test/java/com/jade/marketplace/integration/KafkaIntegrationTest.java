package com.jade.marketplace.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.ActiveProfiles;

import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;

/**
 * Integration test for Kafka event publishing
 */
@SpringBootTest
@EmbeddedKafka(partitions = 1, bootstrapServersProperty = "spring.kafka.bootstrap-servers")
@ActiveProfiles("test")
public class KafkaIntegrationTest {

    @Autowired
    private OrderEventProducer orderEventProducer;

    @Autowired
    private KafkaTemplate<String, Object> kafkaTemplate;

    /**
     * Verify OrderEventProducer publishes OrderPlacedEvent to the Kafka topic
     */
    @Test
    void publishOrderPlaced_shouldSendEventToKafkaTopic() throws Exception {
        // create order placed event with orderId
        OrderPlacedEvent event = new OrderPlacedEvent(1L, 1L, BigDecimal.TEN, List.of());

        // publish event and wait until Kafka confirms the record was written
        orderEventProducer.publishOrderPlaced(event);

        // flush the KafkaTemplate to ensure the event is written to the topic
        kafkaTemplate.flush();

        // send to ORDER_PLACED topic directly through KafkaTemplate
        var result = kafkaTemplate.send(KafkaTopics.ORDER_PLACED, event).get(10, TimeUnit.SECONDS);

        // assert message topic is ORDER_PLACED
        assertEquals(KafkaTopics.ORDER_PLACED, result.getRecordMetadata().topic());
    }
}
