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

                List<OrderLineItemEvent> items,

                // null on events published before checkout recorded it: such an event must not change any cart
                List<CheckoutCartLine> cartLines

) {
        public OrderPlacedEvent(Long orderId, Long buyerId, BigDecimal totalAmount, List<OrderLineItemEvent> items) {
                this(orderId, buyerId, totalAmount, items, null);
        }
}
