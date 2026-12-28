package com.jade.marketplace.shared.kafka.outbox;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.PlatformTransactionManager;

import jakarta.persistence.EntityManagerFactory;

/**
 * Outbox beans for a service: {@code @Import} this and include this package in the service's {@code @EntityScan}.
 * The relay only runs where a Kafka producer exists.
 */
@Configuration(proxyBeanMethods = false)
public class OutboxConfiguration {

    @Bean
    public OutboxStore outboxStore() {
        return new OutboxStore();
    }

    @Bean
    public OutboxRelay outboxRelay(EntityManagerFactory entityManagerFactory,
            PlatformTransactionManager transactionManager, ObjectProvider<KafkaTemplate<String, Object>> kafka,
            @Value("${outbox.relay.enabled:true}") boolean enabled,
            @Value("${outbox.relay.poll-interval-ms:500}") long pollMs,
            @Value("${outbox.relay.batch-size:50}") int batchSize,
            @Value("${outbox.relay.lease-ms:90000}") long leaseMs,
            @Value("${outbox.relay.max-attempts:500}") int maxAttempts,
            @Value("${outbox.relay.initial-backoff-ms:1000}") long initialBackoffMs,
            @Value("${outbox.relay.max-backoff-ms:60000}") long maxBackoffMs,
            @Value("${outbox.relay.failed-retry-interval-ms:900000}") long failedRetryIntervalMs,
            @Value("${outbox.relay.failed-retries:96}") int failedRetries,
            @Value("${outbox.relay.overdue-after-ms:300000}") long overdueAfterMs) {
        KafkaTemplate<String, Object> template = kafka.getIfAvailable();
        OutboxSender sender = template == null ? event -> {
            throw new IllegalStateException("No Kafka producer is configured");
        } : new KafkaOutboxSender(template, Duration.ofSeconds(10));
        OutboxRelay.Settings settings = new OutboxRelay.Settings(Duration.ofMillis(pollMs), batchSize,
                Duration.ofMillis(leaseMs), maxAttempts, Duration.ofMillis(initialBackoffMs),
                Duration.ofMillis(maxBackoffMs), Duration.ofMillis(failedRetryIntervalMs), failedRetries,
                Duration.ofMillis(overdueAfterMs));
        return new OutboxRelay(SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory),
                transactionManager, sender, settings, enabled && template != null);
    }
}
