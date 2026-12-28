package com.jade.marketplace.integration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.DirtiesContext.ClassMode;

import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;

/**
 * Integration test for Kafka event publishing: proves an OrderPlacedEvent
 * published by OrderEventProducer travels through the embedded broker and is
 * read back by an independent consumer with the same content.
 *
 * The test consumer uses its own random group id, so it cannot interfere with
 * any application consumer group, and the broker is private to this test class.
 */
@SpringBootTest
@EmbeddedKafka(partitions = 1, topics = KafkaTopics.ORDER_PLACED)
@IsolatedOrderTest(properties = "spring.datasource.url=jdbc:h2:mem:kafka_it")
@DirtiesContext(classMode = ClassMode.AFTER_CLASS)
public class KafkaIntegrationTest {

    @Autowired
    private OrderEventProducer orderEventProducer;

    @Autowired
    private Environment environment;

    @Test
    void publishOrderPlaced_shouldBeConsumedWithSameContent() {
        IsolatedTestEnvironmentGuard.validateKafka(environment);

        // synthetic, unique event identity
        long orderId = ThreadLocalRandom.current().nextLong(1_000_000L, 9_000_000L);
        OrderPlacedEvent event = new OrderPlacedEvent(orderId, 4242L, new BigDecimal("25.50"),
                List.of(new OrderLineItemEvent(7L, 2), new OrderLineItemEvent(8L, 1)));

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, environment.getProperty("spring.kafka.bootstrap-servers"));
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "kafka-it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        // ignore type headers on the way in: deserialize strictly into the shared event contract
        JsonDeserializer<OrderPlacedEvent> valueDeserializer = new JsonDeserializer<>(OrderPlacedEvent.class, false);
        valueDeserializer.addTrustedPackages("com.jade.marketplace.shared.kafka.events");
        // keep the producer's type header on the record so the test can assert on it
        valueDeserializer.setRemoveTypeHeaders(false);

        try (KafkaConsumer<String, OrderPlacedEvent> consumer = new KafkaConsumer<>(props, new StringDeserializer(),
                valueDeserializer)) {
            consumer.subscribe(List.of(KafkaTopics.ORDER_PLACED));

            orderEventProducer.publishOrderPlaced(event);

            AtomicReference<ConsumerRecord<String, OrderPlacedEvent>> received = new AtomicReference<>();
            await().alias("OrderPlacedEvent for order " + orderId + " on topic " + KafkaTopics.ORDER_PLACED)
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(200))
                    .until(() -> {
                        for (ConsumerRecord<String, OrderPlacedEvent> record : consumer.poll(Duration.ofMillis(200))) {
                            if (record.value() != null && Long.valueOf(orderId).equals(record.value().orderId())) {
                                received.set(record);
                            }
                        }
                        return received.get() != null;
                    });

            ConsumerRecord<String, OrderPlacedEvent> record = received.get();
            assertEquals(KafkaTopics.ORDER_PLACED, record.topic());

            OrderPlacedEvent value = record.value();
            assertEquals(orderId, value.orderId());
            assertEquals(4242L, value.buyerId());
            assertEquals(0, new BigDecimal("25.50").compareTo(value.totalAmount()));
            assertEquals(2, value.items().size());
            assertEquals(7L, value.items().get(0).productId());
            assertEquals(2, value.items().get(0).quantity());
            assertEquals(8L, value.items().get(1).productId());
            assertEquals(1, value.items().get(1).quantity());

            // the producer must advertise the event type so other services can deserialize it
            Header typeHeader = record.headers().lastHeader("__TypeId__");
            assertNotNull(typeHeader, "producer should add the __TypeId__ header");
            assertTrue(new String(typeHeader.value(), StandardCharsets.UTF_8).endsWith("OrderPlacedEvent"));
        }
    }
}
