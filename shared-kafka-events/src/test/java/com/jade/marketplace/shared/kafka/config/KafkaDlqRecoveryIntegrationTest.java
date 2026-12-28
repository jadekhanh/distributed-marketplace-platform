package com.jade.marketplace.shared.kafka.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.JacksonUtils;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;

/**
 * Real-broker tests (private embedded Kafka on loopback, random port, synthetic data only) for
 * {@link KafkaDlqListenerFactory}: every malformed record must be dead-lettered with its original
 * bytes, must not block the partition, and valid events behind it must still be processed.
 *
 * All source records go to ONE single-partition topic, so "valid event after a malformed one"
 * always means the same partition.
 */
@SpringJUnitConfig(KafkaDlqRecoveryIntegrationTest.Config.class)
@EmbeddedKafka(partitions = 1, topics = { KafkaDlqRecoveryIntegrationTest.SOURCE, KafkaTopics.DEAD_LETTER })
@DirtiesContext
class KafkaDlqRecoveryIntegrationTest {

    static final String SOURCE = "t9-orders";
    static final String TYPE_HEADER = "__TypeId__";
    static final String ORDER_PLACED_TYPE = OrderPlacedEvent.class.getName();
    private static final ObjectMapper MAPPER = JacksonUtils.enhancedObjectMapper();

    /** Application-like listener: records what it processed and how often it was invoked per order id. */
    static class Probe {
        final List<Long> processed = new CopyOnWriteArrayList<>();
        final Map<Long, AtomicInteger> attempts = new ConcurrentHashMap<>();

        @KafkaListener(topics = SOURCE, groupId = "t9-listener")
        public void handle(OrderPlacedEvent event) {
            attempts.computeIfAbsent(event.orderId(), k -> new AtomicInteger()).incrementAndGet();
            if (event.orderId() < 0) {
                throw new IllegalStateException("synthetic business failure");
            }
            processed.add(event.orderId());
        }
    }

    @Configuration
    @EnableKafka
    static class Config {
        @Value("${spring.embedded.kafka.brokers}")
        String brokers;

        @Bean
        Probe probe() {
            return new Probe();
        }

        @Bean
        KafkaTemplate<String, Object> kafkaTemplate() {
            return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(Map.of(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers,
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class,
                    ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000)));
        }

        /** Same settings the services get from application.yml: plain JsonDeserializer, trusted package only. */
        @Bean
        ConsumerFactory<String, Object> consumerFactory() {
            return new DefaultKafkaConsumerFactory<>(Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers,
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                    ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                    ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, JsonDeserializer.class,
                    JsonDeserializer.TRUSTED_PACKAGES, "com.jade.marketplace.shared.kafka.events"));
        }

        @Bean
        ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
                ConsumerFactory<String, Object> consumerFactory, KafkaTemplate<String, Object> kafkaTemplate) {
            return KafkaDlqListenerFactory.create(consumerFactory, kafkaTemplate);
        }
    }

    @Autowired
    Probe probe;
    @Autowired
    KafkaTemplate<String, Object> template;
    @Value("${spring.embedded.kafka.brokers}")
    String brokers;

    static KafkaProducer<String, byte[]> rawProducer;
    static KafkaConsumer<String, byte[]> dlqConsumer;
    static final List<ConsumerRecord<String, byte[]>> dlq = new CopyOnWriteArrayList<>();
    static ListAppender<ILoggingEvent> logs;

    private void clients() {
        if (rawProducer != null) {
            return;
        }
        assertThat(brokers).as("tests must only talk to the embedded broker").startsWith("127.0.0.1:");
        rawProducer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class));
        dlqConsumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers,
                ConsumerConfig.GROUP_ID_CONFIG, "t9-dlq-reader-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class));
        dlqConsumer.subscribe(List.of(KafkaTopics.DEAD_LETTER));
        logs = new ListAppender<>();
        logs.start();
        ((Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterAll
    static void tearDown() {
        if (rawProducer != null) {
            rawProducer.close(Duration.ofSeconds(2));
            dlqConsumer.close(Duration.ofSeconds(2));
            ((Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        }
    }

    // ---- helpers -------------------------------------------------------------------------

    private static OrderPlacedEvent event(long id) {
        return new OrderPlacedEvent(id, 1L, new BigDecimal("5.00"), List.of(new OrderLineItemEvent(7L, 1)));
    }

    private static long uniqueId() {
        return Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L) + 1;
    }

    private void sendRaw(byte[] value, String typeHeader) throws Exception {
        ProducerRecord<String, byte[]> r = new ProducerRecord<>(SOURCE, 0, null, "k", value);
        if (typeHeader != null) {
            r.headers().add(TYPE_HEADER, typeHeader.getBytes(StandardCharsets.UTF_8));
        }
        rawProducer.send(r).get();
    }

    private void sendValid(long id) throws Exception {
        template.send(SOURCE, 0, "k", event(id)).get();
    }

    private ConsumerRecord<String, byte[]> awaitDlq(Predicate<ConsumerRecord<String, byte[]>> match) {
        List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).until(() -> {
            dlqConsumer.poll(Duration.ofMillis(200)).forEach(dlq::add);
            dlq.stream().filter(match).findFirst().ifPresent(found::add);
            return !found.isEmpty();
        });
        return found.get(0);
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static boolean hasBytes(ConsumerRecord<String, byte[]> r, byte[] expected) {
        return java.util.Arrays.equals(r.value(), expected);
    }

    private void assertValidEventProcessedAfterwards() throws Exception {
        long id = uniqueId();
        sendValid(id);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(probe.processed).contains(id));
        assertThat(probe.attempts.get(id).get()).as("valid event handled exactly once").isEqualTo(1);
    }

    // ---- tests ---------------------------------------------------------------------------

    @Test
    void validTypedEvent_isProcessedAndNotDeadLettered() throws Exception {
        clients();
        long id = uniqueId();
        sendValid(id);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(probe.processed).contains(id));
        assertThat(probe.attempts.get(id).get()).isEqualTo(1);
        dlqConsumer.poll(Duration.ofMillis(500)).forEach(dlq::add);
        assertThat(dlq).noneMatch(r -> new String(r.value(), StandardCharsets.UTF_8).contains("\"orderId\":" + id));
    }

    @Test
    void missingTypeHeader_goesToDlqWithOriginalBytes_andNextValidEventIsProcessed() throws Exception {
        clients();
        long id = uniqueId();
        byte[] payload = MAPPER.writeValueAsBytes(event(id)); // well-formed JSON, but no type metadata
        sendRaw(payload, null);
        ConsumerRecord<String, byte[]> dead = awaitDlq(r -> hasBytes(r, payload));
        assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo(SOURCE);
        assertThat(dead.partition()).as("DLQ partition mirrors the source partition").isEqualTo(0);
        assertThat(header(dead, "kafka_dlt-exception-fqcn")).contains("DeserializationException");
        assertThat(probe.attempts).doesNotContainKey(id);
        assertValidEventProcessedAfterwards();
    }

    @Test
    void malformedJson_goesToDlqWithOriginalBytes_andNextValidEventIsProcessed() throws Exception {
        clients();
        byte[] payload = ("{\"orderId\": 12, \"synthetic\": truncated-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        sendRaw(payload, ORDER_PLACED_TYPE);
        ConsumerRecord<String, byte[]> dead = awaitDlq(r -> hasBytes(r, payload));
        assertThat(header(dead, "kafka_dlt-original-offset")).isNotNull();
        assertValidEventProcessedAfterwards();
    }

    @Test
    void untrustedTypeHeader_isRejectedWithoutInstantiatingTheClass() throws Exception {
        clients();
        byte[] payload = "{\"orderId\":1}".getBytes(StandardCharsets.UTF_8);
        sendRaw(payload, "java.lang.ProcessBuilder");
        ConsumerRecord<String, byte[]> dead = awaitDlq(r -> hasBytes(r, payload));
        assertThat(header(dead, "kafka_dlt-exception-fqcn")).contains("DeserializationException");
        assertValidEventProcessedAfterwards();
    }

    @Test
    void trustedButWrongEventType_isDeadLetteredWithoutRetries() throws Exception {
        clients();
        long id = uniqueId();
        PaymentProcessedEvent wrong = new PaymentProcessedEvent(id, id, 1L, new BigDecimal("5.00"));
        byte[] payload = MAPPER.writeValueAsBytes(wrong);
        sendRaw(payload, PaymentProcessedEvent.class.getName());
        awaitDlq(r -> hasBytes(r, payload));
        assertThat(probe.attempts).as("handler never invoked for a type it cannot accept").doesNotContainKey(id);
        assertValidEventProcessedAfterwards();
    }

    @Test
    void businessFailure_isRetriedAtMostTwiceThenDeadLetteredAsJson_andPartitionKeepsMoving() throws Exception {
        clients();
        long id = -uniqueId();
        sendValid(id);
        ConsumerRecord<String, byte[]> dead = awaitDlq(
                r -> new String(r.value(), StandardCharsets.UTF_8).contains("\"orderId\":" + id));
        // original payload preserved as the event JSON, original type header kept for replay tooling
        assertThat(MAPPER.readValue(dead.value(), OrderPlacedEvent.class)).isEqualTo(event(id));
        assertThat(header(dead, TYPE_HEADER)).isEqualTo(ORDER_PLACED_TYPE);
        assertThat(header(dead, "kafka_dlt-exception-fqcn")).contains("ListenerExecutionFailedException");
        assertThat(probe.attempts.get(id).get()).as("1 delivery + 2 retries").isEqualTo(3);
        Thread.sleep(3000);
        assertThat(probe.attempts.get(id).get()).as("no further attempts after dead-lettering").isEqualTo(3);
        assertValidEventProcessedAfterwards();
    }

    @Test
    void failedRecords_doNotLeakPayloadIntoLogsOrDlqExceptionHeaders() throws Exception {
        clients();
        String marker = "SECRET-MARKER-" + UUID.randomUUID();
        byte[] payload = ("{\"orderId\": 1, \"card\": \"" + marker + "\"").getBytes(StandardCharsets.UTF_8); // truncated JSON
        sendRaw(payload, ORDER_PLACED_TYPE);
        ConsumerRecord<String, byte[]> dead = awaitDlq(r -> hasBytes(r, payload));
        assertThat(header(dead, "kafka_dlt-exception-message")).doesNotContain(marker);
        assertThat(header(dead, "kafka_dlt-exception-stacktrace")).doesNotContain(marker);
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).isNotNull();
        for (ILoggingEvent e : new ArrayList<>(logs.list)) {
            assertThat(e.getFormattedMessage()).doesNotContain(marker);
            for (IThrowableProxy t = e.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(marker);
            }
        }
        assertValidEventProcessedAfterwards();
    }

    @Test
    void unpublishableDeadLetter_isNotCommittedAsRecovered_andRetriesStayBounded() throws Exception {
        clients();
        String topic = "t9-orders-dead";
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", brokers))) {
            admin.createTopics(List.of(new org.apache.kafka.clients.admin.NewTopic(topic, 1, (short) 1))).all().get();
        }
        // Consumer side talks to the real embedded broker, but the dead-letter producer points at a closed port.
        ConcurrentKafkaListenerContainerFactory<String, Object> factory = KafkaDlqListenerFactory.create(
                new DefaultKafkaConsumerFactory<>(Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers,
                        ConsumerConfig.GROUP_ID_CONFIG, "t9-dead",
                        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                        ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                        ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, JsonDeserializer.class,
                        JsonDeserializer.TRUSTED_PACKAGES, "com.jade.marketplace.shared.kafka.events")),
                new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1",
                        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class,
                        ProducerConfig.MAX_BLOCK_MS_CONFIG, 1000))));
        var container = factory.createContainer(topic);
        AtomicInteger delivered = new AtomicInteger();
        container.getContainerProperties().setMessageListener(
                (org.springframework.kafka.listener.MessageListener<String, Object>) r -> delivered.incrementAndGet());
        int logsBefore = logs.list.size();
        container.start();
        try {
            ProducerRecord<String, byte[]> r = new ProducerRecord<>(topic, 0, null, "k",
                    "not-json-synthetic".getBytes(StandardCharsets.UTF_8));
            r.headers().add(TYPE_HEADER, ORDER_PLACED_TYPE.getBytes(StandardCharsets.UTF_8));
            rawProducer.send(r).get();
            Thread.sleep(15_000);
            try (Admin admin = Admin.create(Map.of("bootstrap.servers", brokers))) {
                Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets("t9-dead")
                        .partitionsToOffsetAndMetadata().get();
                OffsetAndMetadata p0 = committed.get(new TopicPartition(topic, 0));
                assertThat(p0 == null || p0.offset() == 0)
                        .as("offset must not advance past a record whose dead-letter publication failed").isTrue();
            }
            long failures = logs.list.stream().skip(logsBefore)
                    .filter(e -> e.getFormattedMessage().contains("Dead-letter publication") || e.getFormattedMessage().contains("Recovery of record"))
                    .count();
            assertThat(failures).as("recovery attempts are paced, not a hot loop").isBetween(1L, 30L);
            assertThat(delivered.get()).as("record never reaches the listener").isZero();
        } finally {
            container.stop();
        }
    }
}
