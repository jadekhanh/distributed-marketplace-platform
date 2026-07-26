package com.jade.cartservice.kafka.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ProcessedKafkaEventRepository extends JpaRepository<ProcessedKafkaEvent, Long> {

    boolean existsByConsumerGroupAndEventKey(String consumerGroup, String eventKey);
}
