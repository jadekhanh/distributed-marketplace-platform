package com.jade.marketplace.shared.kafka.events;

import java.math.BigDecimal;

/**
 * Event published when inventory is fully reserved for an order
 */
public record InventoryReservedEvent(

                Long orderId,

                Long buyerId,

                BigDecimal totalAmount

) {
}
