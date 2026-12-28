package com.jade.marketplace.shared.kafka.outbox;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaOperations;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Sends the stored event with the service's normal producer, so payload format and {@code __TypeId__} header are
 * what consumers already expect. The stable event id travels in the {@code eventId} header.
 */
public class KafkaOutboxSender implements OutboxSender {

    private static final String EVENT_PACKAGE = "com.jade.marketplace.shared.kafka.events.";

    private final KafkaOperations<String, Object> kafka;
    private final Duration timeout;
    private final ObjectMapper mapper = new ObjectMapper();

    public KafkaOutboxSender(KafkaOperations<String, Object> kafka, Duration timeout) {
        this.kafka = kafka;
        this.timeout = timeout;
    }

    @Override
    public void send(OutboxEvent event) throws Exception {
        if (!event.getEventType().startsWith(EVENT_PACKAGE)) {
            throw new IllegalStateException("Refusing to publish an unknown event type");
        }
        Object value = mapper.readValue(event.getPayload(), Class.forName(event.getEventType()));
        ProducerRecord<String, Object> record = new ProducerRecord<>(event.getTopic(), event.getMessageKey(), value);
        record.headers().add("eventId", event.getEventId().getBytes(StandardCharsets.UTF_8));
        kafka.send(record).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }
}
