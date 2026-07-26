package com.jade.marketplace.order;

import java.util.Objects;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import com.jade.marketplace.kafka.idempotency.KafkaIdempotencyService;
import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.OrderConfirmedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

import jakarta.transaction.Transactional;

/**
 * Kafka consumer that updates order status from inventory and payment checkout
 * events
 */
@Component
public class OrderStatusConsumer {

    private static final String GROUP_INVENTORY_RESERVED = "order-service-inventory-reserved";
    private static final String GROUP_INVENTORY_FAILED = "order-service-inventory-failed";
    private static final String GROUP_PAYMENT_PROCESSED = "order-service-payment-processed";
    private static final String GROUP_PAYMENT_FAILED = "order-service-payment-failed";

    private final OrderRepository orderRepository;
    private final OrderEventProducer orderEventProducer;
    private final KafkaIdempotencyService idempotencyService;

    public OrderStatusConsumer(OrderRepository orderRepository, OrderEventProducer orderEventProducer,
            KafkaIdempotencyService idempotencyService) {
        this.orderRepository = orderRepository;
        this.orderEventProducer = orderEventProducer;
        this.idempotencyService = idempotencyService;
    }

    /**
     * Moves an order from PENDING to PROCESSING after inventory is reserved
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVED, groupId = GROUP_INVENTORY_RESERVED)
    public void handleInventoryReserved(InventoryReservedEvent event) {
        idempotencyService.runOnce(GROUP_INVENTORY_RESERVED,
                KafkaEventKeys.orderEvent(KafkaTopics.INVENTORY_RESERVED, event.orderId()),
                () -> updateStatusIfMatches(event.orderId(), OrderStatus.PENDING, OrderStatus.PROCESSING));
    }

    /**
     * Moves an order from PENDING to CANCELLED when inventory reservation fails
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVATION_FAILED, groupId = GROUP_INVENTORY_FAILED)
    public void handleInventoryReservationFailed(InventoryReservationFailedEvent event) {
        idempotencyService.runOnce(GROUP_INVENTORY_FAILED,
                KafkaEventKeys.orderEvent(KafkaTopics.INVENTORY_RESERVATION_FAILED, event.orderId()),
                () -> updateStatusIfMatches(event.orderId(), OrderStatus.PENDING, OrderStatus.CANCELLED));
    }

    /**
     * Moves an order from PROCESSING to CONFIRMED and publishes ORDER_CONFIRMED
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = GROUP_PAYMENT_PROCESSED)
    public void handlePaymentProcessed(PaymentProcessedEvent event) {
        idempotencyService.runOnce(GROUP_PAYMENT_PROCESSED,
                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_PROCESSED, event.orderId()),
                () -> {
                    if (updateStatusIfMatches(event.orderId(), OrderStatus.PROCESSING, OrderStatus.CONFIRMED)) {
                        orderEventProducer.publishOrderConfirmed(
                                new OrderConfirmedEvent(event.orderId(), event.buyerId(), event.totalAmount()));
                    }
                });
    }

    /**
     * Moves an order to CANCELLED when payment fails during checkout
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = GROUP_PAYMENT_FAILED)
    public void handlePaymentFailed(PaymentFailedEvent event) {
        idempotencyService.runOnce(GROUP_PAYMENT_FAILED,
                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_FAILED, event.orderId()),
                () -> {
                    Order order = findOrder(event.orderId());
                    if (order.getStatus() != OrderStatus.CANCELLED) {
                        order.setStatus(OrderStatus.CANCELLED);
                        orderRepository.save(order);
                    }
                });
    }

    /**
     * Updates order status only when the current status matches the expected value
     */
    @Transactional
    protected boolean updateStatusIfMatches(@NonNull Long orderId, OrderStatus expected, OrderStatus next) {
        Order order = findOrder(orderId);
        if (order.getStatus() == expected) {
            order.setStatus(next);
            orderRepository.save(order);
            return true;
        }
        return false;
    }

    /**
     * Loads an order by id or throws if it does not exist
     */
    private Order findOrder(@NonNull Long orderId) {
        return Objects.requireNonNull(orderRepository.findById(orderId)
                .orElseThrow(() -> new com.jade.marketplace.exception.ResourceNotFoundException(
                        "Cannot find order by its id: " + orderId)));
    }
}
