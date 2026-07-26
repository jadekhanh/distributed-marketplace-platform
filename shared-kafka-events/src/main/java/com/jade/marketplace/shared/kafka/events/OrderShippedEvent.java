package com.jade.marketplace.shared.kafka.events;

public record OrderShippedEvent(
                Long orderId,
                Long buyerId) {
}
