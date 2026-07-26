package com.jade.marketplace.shared.kafka.events;

import java.math.BigDecimal;

public record OrderConfirmedEvent(
                Long orderId,
                Long buyerId,
                BigDecimal totalAmount) {
}
