package com.jade.inventoryservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.inventoryservice.fulfillment.InventoryFulfillmentService;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

@Component
public class InventoryConsumer {

    private final InventoryFulfillmentService inventoryFulfillmentService;

    public InventoryConsumer(InventoryFulfillmentService inventoryFulfillmentService) {
        this.inventoryFulfillmentService = inventoryFulfillmentService;
    }

    @KafkaListener(topics = KafkaTopics.ORDER_PLACED, groupId = "inventory-service-order-placed")
    public void handleOrderPlaced(OrderPlacedEvent event) {
        inventoryFulfillmentService.reserveInventoryForOrder(event);
    }

    @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = "inventory-service-payment-processed")
    public void handlePaymentProcessed(PaymentProcessedEvent event) {
        inventoryFulfillmentService.confirmInventoryForOrder(event.orderId());
    }

    @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = "inventory-service-payment-failed")
    public void handlePaymentFailed(PaymentFailedEvent event) {
        inventoryFulfillmentService.releaseInventoryForOrder(event.orderId());
    }

    @KafkaListener(topics = KafkaTopics.ORDER_CANCELLED, groupId = "inventory-service-order-cancelled")
    public void handleOrderCancelled(OrderCancelledEvent event) {
        inventoryFulfillmentService.releaseInventoryForOrder(event.orderId());
    }
}
