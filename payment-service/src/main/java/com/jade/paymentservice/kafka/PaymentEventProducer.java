package com.jade.paymentservice.kafka;

import com.jade.marketplace.shared.kafka.outbox.OutboxStore;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

/**
 * Records checkout events in the transactional outbox. Call inside the transaction that changes the business state;
 * the event is published after that transaction commits.
 */
@Component
public class PaymentEventProducer {

    private final OutboxStore outbox;

    public PaymentEventProducer(OutboxStore outbox) {
        this.outbox = outbox;
    }

    public void publishPaymentProcessed(PaymentProcessedEvent event) {
        outbox.append(KafkaTopics.PAYMENT_PROCESSED, event.orderId(), event);
    }

    public void publishPaymentFailed(PaymentFailedEvent event) {
        outbox.append(KafkaTopics.PAYMENT_FAILED, event.orderId(), event);
    }
}
