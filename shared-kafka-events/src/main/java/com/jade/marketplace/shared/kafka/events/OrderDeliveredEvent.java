package com.jade.marketplace.shared.kafka.events;

public record OrderDeliveredEvent(
                Long orderId,
                Long buyerId) {
}
