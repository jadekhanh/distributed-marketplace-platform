package com.jade.marketplace.shared.kafka.events;

/**
 * One order line sent on Kafka so downstream services do not query the order
 * database
 */
public record OrderLineItemEvent(

                Long productId,

                Integer quantity

) {
}
