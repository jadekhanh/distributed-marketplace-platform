package com.jade.marketplace.shared.kafka.events;

public record PaymentFailedEvent(

                Long orderId,

                Long buyerId,

                String reason

) {
}
