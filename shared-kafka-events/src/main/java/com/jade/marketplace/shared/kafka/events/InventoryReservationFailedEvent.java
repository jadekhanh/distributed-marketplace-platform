package com.jade.marketplace.shared.kafka.events;

public record InventoryReservationFailedEvent(

                Long orderId,

                Long buyerId,

                String reason

) {
}
