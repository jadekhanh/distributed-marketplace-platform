package com.jade.inventoryservice.kafka;

import com.jade.marketplace.shared.kafka.outbox.OutboxStore;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;

/**
 * Records checkout events in the transactional outbox. Call inside the transaction that changes the business state;
 * the event is published after that transaction commits.
 */
@Component
public class InventoryEventProducer {

    private final OutboxStore outbox;

    public InventoryEventProducer(OutboxStore outbox) {
        this.outbox = outbox;
    }

    public void publishInventoryReserved(InventoryReservedEvent event) {
        outbox.append(KafkaTopics.INVENTORY_RESERVED, event.orderId(), event);
    }

    public void publishInventoryReservationFailed(InventoryReservationFailedEvent event) {
        outbox.append(KafkaTopics.INVENTORY_RESERVATION_FAILED, event.orderId(), event);
    }
}
