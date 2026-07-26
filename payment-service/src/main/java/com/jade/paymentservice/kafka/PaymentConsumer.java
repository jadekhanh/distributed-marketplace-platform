package com.jade.paymentservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.paymentservice.fulfillment.PaymentFulfillmentService;
import com.jade.paymentservice.kafka.idempotency.KafkaIdempotencyService;

/**
 * Kafka consumer that processes and refunds payments during checkout
 */
@Component
public class PaymentConsumer {

    private static final String GROUP_INVENTORY_RESERVED = "payment-service-inventory-reserved";
    private static final String GROUP_ORDER_CANCELLED = "payment-service-order-cancelled";

    private final PaymentFulfillmentService paymentFulfillmentService;
    private final KafkaIdempotencyService idempotencyService;

    public PaymentConsumer(PaymentFulfillmentService paymentFulfillmentService,
            KafkaIdempotencyService idempotencyService) {
        this.paymentFulfillmentService = paymentFulfillmentService;
        this.idempotencyService = idempotencyService;
    }

    /**
     * Simulates payment after inventory is reserved for an order
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVED, groupId = GROUP_INVENTORY_RESERVED)
    public void handleInventoryReserved(InventoryReservedEvent event) {
        idempotencyService.runOnce(GROUP_INVENTORY_RESERVED,
                KafkaEventKeys.orderEvent(KafkaTopics.INVENTORY_RESERVED, event.orderId()),
                () -> paymentFulfillmentService.processPaymentForOrder(event));
    }

    /**
     * Refunds a completed payment when an order is cancelled after checkout
     */
    @KafkaListener(topics = KafkaTopics.ORDER_CANCELLED, groupId = GROUP_ORDER_CANCELLED)
    public void handleOrderCancelled(OrderCancelledEvent event) {
        idempotencyService.runOnce(GROUP_ORDER_CANCELLED,
                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_CANCELLED, event.orderId()),
                () -> paymentFulfillmentService.refundPaymentForOrderIfExists(event.orderId()));
    }
}
