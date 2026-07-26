package com.jade.marketplace.shared.kafka.events;

/**
 * Event published when an order is cancelled
 */
public record OrderCancelledEvent(

                Long orderId,

                Long userId,

                String reason

) {
}
