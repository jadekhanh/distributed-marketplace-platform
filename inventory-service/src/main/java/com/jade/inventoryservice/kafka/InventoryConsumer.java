package com.jade.inventoryservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.inventoryservice.fulfillment.InventoryFulfillmentService;
import com.jade.inventoryservice.kafka.idempotency.KafkaIdempotencyService;
import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

@Component
public class InventoryConsumer {

    private static final String GROUP_ORDER_PLACED = "inventory-service-order-placed";
    private static final String GROUP_PAYMENT_PROCESSED = "inventory-service-payment-processed";
    private static final String GROUP_PAYMENT_FAILED = "inventory-service-payment-failed";
    private static final String GROUP_ORDER_CANCELLED = "inventory-service-order-cancelled";

    private final InventoryFulfillmentService inventoryFulfillmentService;
    private final KafkaIdempotencyService idempotencyService;

    public InventoryConsumer(InventoryFulfillmentService inventoryFulfillmentService,
            KafkaIdempotencyService idempotencyService) {
        this.inventoryFulfillmentService = inventoryFulfillmentService;
        this.idempotencyService = idempotencyService;
    }

    @KafkaListener(topics = KafkaTopics.ORDER_PLACED, groupId = GROUP_ORDER_PLACED)
    public void handleOrderPlaced(OrderPlacedEvent event) {
        idempotencyService.runOnce(GROUP_ORDER_PLACED,
                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_PLACED, event.orderId()),
                () -> inventoryFulfillmentService.reserveInventoryForOrder(event));
    }

    @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = GROUP_PAYMENT_PROCESSED)
    public void handlePaymentProcessed(PaymentProcessedEvent event) {
        idempotencyService.runOnce(GROUP_PAYMENT_PROCESSED,
                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_PROCESSED, event.orderId()),
                () -> inventoryFulfillmentService.confirmInventoryForOrder(event.orderId()));
    }

    @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = GROUP_PAYMENT_FAILED)
    public void handlePaymentFailed(PaymentFailedEvent event) {
        idempotencyService.runOnce(GROUP_PAYMENT_FAILED,
                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_FAILED, event.orderId()),
                () -> inventoryFulfillmentService.releaseInventoryForOrder(event.orderId()));
    }

    @KafkaListener(topics = KafkaTopics.ORDER_CANCELLED, groupId = GROUP_ORDER_CANCELLED)
    public void handleOrderCancelled(OrderCancelledEvent event) {
        idempotencyService.runOnce(GROUP_ORDER_CANCELLED,
                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_CANCELLED, event.orderId()),
                () -> inventoryFulfillmentService.releaseInventoryForOrder(event.orderId()));
    }
}
