package com.jade.marketplace.shared.kafka.events;

import java.math.BigDecimal;

public record ProductUpdatedEvent(
                Long productId,
                String name,
                BigDecimal price,
                Integer quantity,
                Long sellerProfileId) {
}
