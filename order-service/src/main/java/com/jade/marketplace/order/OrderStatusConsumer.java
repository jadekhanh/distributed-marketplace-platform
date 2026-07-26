package com.jade.marketplace.order;

import java.util.Objects;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

import jakarta.transaction.Transactional;

/**
 * Kafka consumer — listens for messages on Kafka topics and runs handler
 * methods
 * when events arrive
 * Spring Kafka calls these methods automatically via KafkaListener
 * No service invokes this class directly
 *
 * Checkout flow this consumer completes:
 * placeOrder (PENDING) -> inventory-service publishes INVENTORY_RESERVED or
 * INVENTORY_RESERVATION_FAILED -> this consumer moves order to PROCESSING or
 * CANCELLED -> payment-service publishes PAYMENT_PROCESSED or PAYMENT_FAILED ->
 * this consumer moves order to CONFIRMED or CANCELLED
 */
@Component
public class OrderStatusConsumer {

    private final OrderRepository orderRepository;

    public OrderStatusConsumer(OrderRepository orderRepository) {
        this.orderRepository = orderRepository;
    }

    /**
     * Called when inventory-service successfully reserves stock for an order
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVED, groupId = "order-service-inventory-reserved")
    @Transactional
    public void handleInventoryReserved(InventoryReservedEvent event) {
        updateStatusIfMatches(event.orderId(), OrderStatus.PENDING, OrderStatus.PROCESSING);
    }

    /**
     * Called when inventory-service cannot reserve enough stock for an order
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVATION_FAILED, groupId = "order-service-inventory-failed")
    @Transactional
    public void handleInventoryReservationFailed(InventoryReservationFailedEvent event) {
        updateStatusIfMatches(event.orderId(), OrderStatus.PENDING, OrderStatus.CANCELLED);
    }

    /**
     * Called when payment-service successfully charges the buyer after stock is
     * reserved
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = "order-service-payment-processed")
    @Transactional
    public void handlePaymentProcessed(PaymentProcessedEvent event) {
        updateStatusIfMatches(event.orderId(), OrderStatus.PROCESSING, OrderStatus.CONFIRMED);
    }

    /**
     * Called when payment-service fails to process payment for an order
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = "order-service-payment-failed")
    @Transactional
    public void handlePaymentFailed(PaymentFailedEvent event) {
        Order order = findOrder(event.orderId());
        if (order.getStatus() != OrderStatus.CANCELLED) {
            order.setStatus(OrderStatus.CANCELLED);
            orderRepository.save(order);
        }
    }

    /**
     * Updates order status only when it is still in the expected current state
     * This private method is called by this Kafka consumer when an event arrives
     * and need
     * to update the order status
     */
    private void updateStatusIfMatches(@NonNull Long orderId, OrderStatus expected, OrderStatus next) {
        Order order = findOrder(orderId);
        if (order.getStatus() == expected) {
            order.setStatus(next);
            orderRepository.save(order);
        }
    }

    /**
     * Loads an order by id or throws when the order does not exist
     */
    private Order findOrder(@NonNull Long orderId) {
        return Objects.requireNonNull(orderRepository.findById(orderId)
                .orElseThrow(() -> new com.jade.marketplace.exception.ResourceNotFoundException(
                        "Cannot find order by its id: " + orderId)));
    }
}
