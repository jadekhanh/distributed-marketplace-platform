package com.jade.marketplace.shared.kafka;

/**
 * Builds stable idempotency keys for Kafka consumer handlers
 */
public final class KafkaEventKeys {

    private KafkaEventKeys() {
    }

    public static String orderEvent(String topic, Long orderId) {
        return topic + ":" + orderId;
    }

    public static String productEvent(String topic, Long productId) {
        return topic + ":" + productId;
    }

    public static String reviewEvent(String topic, Long reviewId) {
        return topic + ":" + reviewId;
    }
}
