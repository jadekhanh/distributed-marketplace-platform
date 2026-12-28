package com.jade.inventoryservice.kafka.idempotency;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class KafkaIdempotencyService {

    private final ProcessedKafkaEventRepository repository;

    public KafkaIdempotencyService(ProcessedKafkaEventRepository repository) {
        this.repository = repository;
    }

    /**
     * The marker commits or rolls back together with the action's database changes. READ_COMMITTED so that an action
     * which had to wait for a row lock sees what the previous holder committed (and takes no gap locks).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void runOnce(String consumerGroup, String eventKey, Runnable action) {
        if (repository.existsByConsumerGroupAndEventKey(consumerGroup, eventKey)) {
            return;
        }
        action.run();
        repository.save(new ProcessedKafkaEvent(consumerGroup, eventKey, LocalDateTime.now()));
    }
}
