package com.jade.marketplace.shared.kafka;

/**
 * Central place for Kafka topic names shared across services
 */
public final class KafkaTopics {

    private KafkaTopics() {
    }

    public static final String ORDER_PLACED = "order-placed";
    public static final String INVENTORY_RESERVED = "inventory-reserved";
    public static final String INVENTORY_RESERVATION_FAILED = "inventory-reservation-failed";

    public static final String PAYMENT_PROCESSED = "payment-processed";
    public static final String PAYMENT_FAILED = "payment-failed";

    public static final String ORDER_CONFIRMED = "order-confirmed";
    public static final String ORDER_SHIPPED = "order-shipped";
    public static final String ORDER_DELIVERED = "order-delivered";
    public static final String ORDER_CANCELLED = "order-cancelled";

    public static final String PRODUCT_UPDATED = "product-updated";
    public static final String REVIEW_ADDED = "review-added";

    public static final String NOTIFICATION_CREATED = "notification-created";

    public static final String DEAD_LETTER = "marketplace-dlq";

    /** Partitions of every topic. The dead-letter topic maps source partition N to DLQ partition N,
     *  so it must have at least as many partitions as any source topic. */
    public static final int PARTITIONS = 3;

    /** Single-broker demonstration cluster. */
    public static final short REPLICATION_FACTOR = 1;

    /** Every topic the platform uses, including the dead-letter topic.
     *  scripts/kafka/topics.txt (Compose provisioning) must list exactly these. */
    public static final java.util.List<String> ALL = java.util.List.of(
            ORDER_PLACED, INVENTORY_RESERVED, INVENTORY_RESERVATION_FAILED,
            PAYMENT_PROCESSED, PAYMENT_FAILED,
            ORDER_CONFIRMED, ORDER_SHIPPED, ORDER_DELIVERED, ORDER_CANCELLED,
            PRODUCT_UPDATED, REVIEW_ADDED, NOTIFICATION_CREATED, DEAD_LETTER);
}
