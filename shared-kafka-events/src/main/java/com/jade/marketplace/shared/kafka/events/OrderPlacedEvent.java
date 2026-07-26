package com.jade.marketplace.shared.kafka.events;

import java.math.BigDecimal;
import java.util.List;

/**
 * Event published when an order is placed
 */
public record OrderPlacedEvent(

                Long orderId,

                Long buyerId,

                BigDecimal totalAmount,

                List<OrderLineItemEvent> items

) {
}
