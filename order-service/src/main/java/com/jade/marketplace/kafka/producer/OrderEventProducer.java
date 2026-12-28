package com.jade.marketplace.kafka.producer;

import com.jade.marketplace.shared.kafka.outbox.OutboxStore;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderConfirmedEvent;
import com.jade.marketplace.shared.kafka.events.OrderDeliveredEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.OrderShippedEvent;

/**
 * Kafka producer for order-related events
 * 
 * Note:
 * Kafka producer publishes events to Kafka topics and sends messages into Kafka
 */
/**
 * Records checkout events in the transactional outbox. Call inside the transaction that changes the business state;
 * the event is published after that transaction commits.
 */
@Component
public class OrderEventProducer {

    private final OutboxStore outbox;

    public OrderEventProducer(OutboxStore outbox) {
        this.outbox = outbox;
    }

    public void publishOrderPlaced(OrderPlacedEvent event) {
        outbox.append(KafkaTopics.ORDER_PLACED, event.orderId(), event);
    }

    public void publishOrderCancelled(OrderCancelledEvent event) {
        outbox.append(KafkaTopics.ORDER_CANCELLED, event.orderId(), event);
    }

    public void publishOrderConfirmed(OrderConfirmedEvent event) {
        outbox.append(KafkaTopics.ORDER_CONFIRMED, event.orderId(), event);
    }

    public void publishOrderShipped(OrderShippedEvent event) {
        outbox.append(KafkaTopics.ORDER_SHIPPED, event.orderId(), event);
    }

    public void publishOrderDelivered(OrderDeliveredEvent event) {
        outbox.append(KafkaTopics.ORDER_DELIVERED, event.orderId(), event);
    }
}
