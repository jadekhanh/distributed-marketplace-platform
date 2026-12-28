package com.jade.marketplace.order;

import java.util.Set;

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

    // Each event type has its own topic and consumer group, so outcomes of one order can arrive in any order.
    // Transitions are only forward from the states checkout owns; CANCELLED and fulfilled states never regress.
    private static final Set<OrderStatus> IN_CHECKOUT = Set.of(OrderStatus.PENDING, OrderStatus.PROCESSING);

    /**
     * Moves an order from PENDING to PROCESSING after inventory is reserved
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVED, groupId = GROUP_INVENTORY_RESERVED)
    public void handleInventoryReserved(InventoryReservedEvent event) {
        idempotencyService.runOnce(GROUP_INVENTORY_RESERVED,
                KafkaEventKeys.orderEvent(KafkaTopics.INVENTORY_RESERVED, event.orderId()),
                () -> transition(event.orderId(), Set.of(OrderStatus.PENDING), OrderStatus.PROCESSING));
    }

    /**
     * Cancels an order still in checkout when inventory reservation fails
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVATION_FAILED, groupId = GROUP_INVENTORY_FAILED)
    public void handleInventoryReservationFailed(InventoryReservationFailedEvent event) {
        idempotencyService.runOnce(GROUP_INVENTORY_FAILED,
                KafkaEventKeys.orderEvent(KafkaTopics.INVENTORY_RESERVATION_FAILED, event.orderId()),
                () -> transition(event.orderId(), IN_CHECKOUT, OrderStatus.CANCELLED));
    }

    /**
     * Confirms an order still in checkout (the payment outcome may overtake the reservation outcome) and records
     * ORDER_CONFIRMED. A cancelled order stays cancelled; payment-service refunds it on ORDER_CANCELLED.
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = GROUP_PAYMENT_PROCESSED)
    public void handlePaymentProcessed(PaymentProcessedEvent event) {
        idempotencyService.runOnce(GROUP_PAYMENT_PROCESSED,
                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_PROCESSED, event.orderId()),
                () -> {
                    if (transition(event.orderId(), IN_CHECKOUT, OrderStatus.CONFIRMED)) {
                        orderEventProducer.publishOrderConfirmed(
                                new OrderConfirmedEvent(event.orderId(), event.buyerId(), event.totalAmount()));
                    }
                });
    }

    /**
     * Cancels an order still in checkout when payment fails
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = GROUP_PAYMENT_FAILED)
    public void handlePaymentFailed(PaymentFailedEvent event) {
        idempotencyService.runOnce(GROUP_PAYMENT_FAILED,
                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_FAILED, event.orderId()),
                () -> transition(event.orderId(), IN_CHECKOUT, OrderStatus.CANCELLED));
    }

    /** Locks the order and moves it to {@code next} only from one of the {@code expected} states. */
    private boolean transition(@NonNull Long orderId, Set<OrderStatus> expected, OrderStatus next) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new com.jade.marketplace.exception.ResourceNotFoundException(
                        "Cannot find order by its id: " + orderId));
        if (!expected.contains(order.getStatus())) {
            return false;
        }
        order.setStatus(next);
        orderRepository.save(order);
        return true;
    }
}
