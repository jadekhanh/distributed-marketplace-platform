package com.jade.marketplace.shared.kafka.events;

import java.math.BigDecimal;

public record PaymentProcessedEvent(

                Long paymentId,

                Long orderId,

                Long buyerId,

                BigDecimal totalAmount

) {
}
