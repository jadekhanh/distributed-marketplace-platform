package com.jade.notificationservice.kafka.idempotency;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

@Entity
@Table(name = "processed_kafka_events", uniqueConstraints = @UniqueConstraint(columnNames = { "consumer_group",
        "event_key" }))
public class ProcessedKafkaEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "consumer_group", nullable = false)
    private String consumerGroup;

    @Column(name = "event_key", nullable = false)
    private String eventKey;

    @Column(name = "processed_at", nullable = false)
    private LocalDateTime processedAt;

    protected ProcessedKafkaEvent() {
    }

    public ProcessedKafkaEvent(String consumerGroup, String eventKey, LocalDateTime processedAt) {
        this.consumerGroup = consumerGroup;
        this.eventKey = eventKey;
        this.processedAt = processedAt;
    }
}
