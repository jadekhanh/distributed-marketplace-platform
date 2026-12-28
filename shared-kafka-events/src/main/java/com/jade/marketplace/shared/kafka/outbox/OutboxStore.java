package com.jade.marketplace.shared.kafka.outbox;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/** Enqueues events in the caller's transaction: they exist only if that transaction commits. */
public class OutboxStore {

    private final ObjectMapper mapper = new ObjectMapper();

    @PersistenceContext
    private EntityManager entityManager;

    /** All checkout events are about one order; the order id is both the Kafka key and the operation identity. */
    @Transactional
    public void append(String topic, Long orderId, Object event) {
        String payload;
        try {
            payload = mapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize event for topic " + topic, e);
        }
        entityManager.persist(new OutboxEvent(topic + ":" + orderId, topic, String.valueOf(orderId),
                event.getClass().getName(), payload, now()));
    }

    static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
