package com.jade.notificationservice.kafka.idempotency;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;

import jakarta.transaction.Transactional;

@Service
public class KafkaIdempotencyService {

    private final ProcessedKafkaEventRepository repository;

    public KafkaIdempotencyService(ProcessedKafkaEventRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public void runOnce(String consumerGroup, String eventKey, Runnable action) {
        if (repository.existsByConsumerGroupAndEventKey(consumerGroup, eventKey)) {
            return;
        }
        action.run();
        repository.save(new ProcessedKafkaEvent(consumerGroup, eventKey, LocalDateTime.now()));
    }
}
