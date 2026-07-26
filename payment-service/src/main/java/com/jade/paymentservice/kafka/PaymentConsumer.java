package com.jade.paymentservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.paymentservice.fulfillment.PaymentFulfillmentService;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;

@Component
public class PaymentConsumer {

    private final PaymentFulfillmentService paymentFulfillmentService;

    public PaymentConsumer(PaymentFulfillmentService paymentFulfillmentService) {
        this.paymentFulfillmentService = paymentFulfillmentService;
    }

    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVED, groupId = "payment-service-inventory-reserved")
    public void handleInventoryReserved(InventoryReservedEvent event) {
        paymentFulfillmentService.processPaymentForOrder(event);
    }

    @KafkaListener(topics = KafkaTopics.ORDER_CANCELLED, groupId = "payment-service-order-cancelled")
    public void handleOrderCancelled(OrderCancelledEvent event) {
        paymentFulfillmentService.refundPaymentForOrderIfExists(event.orderId());
    }
}
