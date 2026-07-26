package com.jade.paymentservice.fulfillment;

import java.util.UUID;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;
import com.jade.paymentservice.kafka.PaymentEventProducer;
import com.jade.paymentservice.payment.Payment;
import com.jade.paymentservice.payment.PaymentRepository;
import com.jade.paymentservice.payment.PaymentStatus;

import jakarta.transaction.Transactional;

@Service
public class PaymentFulfillmentService {

    private final PaymentRepository paymentRepository;
    private final PaymentEventProducer paymentEventProducer;

    public PaymentFulfillmentService(
            PaymentRepository paymentRepository,
            PaymentEventProducer paymentEventProducer) {
        this.paymentRepository = paymentRepository;
        this.paymentEventProducer = paymentEventProducer;
    }

    /**
     * Simulates payment after inventory is reserved and publishes PAYMENT_PROCESSED
     * or PAYMENT_FAILED
     */
    @Transactional
    public void processPaymentForOrder(@NonNull InventoryReservedEvent event) {
        if (paymentRepository.existsByOrderId(event.orderId())) {
            return;
        }

        try {
            Payment payment = new Payment(event.orderId(), event.totalAmount());
            payment.markCompleted(createTransactionId());
            Payment savedPayment = paymentRepository.save(payment);

            paymentEventProducer.publishPaymentProcessed(new PaymentProcessedEvent(
                    savedPayment.getId(), savedPayment.getOrderId(), event.buyerId(), savedPayment.getTotalAmount()));
        } catch (Exception e) {
            Payment failedPayment = new Payment(event.orderId(), event.totalAmount());
            failedPayment.markFailed();
            paymentRepository.save(failedPayment);
            paymentEventProducer
                    .publishPaymentFailed(new PaymentFailedEvent(event.orderId(), event.buyerId(), e.getMessage()));
        }
    }

    /**
     * Refunds a completed payment when an order is cancelled after checkout
     */
    @Transactional
    public void refundPaymentForOrderIfExists(@NonNull Long orderId) {
        if (!paymentRepository.existsByOrderId(orderId)) {
            return;
        }

        Payment payment = paymentRepository.findByOrderId(orderId).orElseThrow();
        if (payment.getStatus() == PaymentStatus.COMPLETED) {
            payment.markRefunded(createRefundTransactionId());
            paymentRepository.save(payment);
        }
    }

    /**
     * Generates a fake transaction id for simulated successful payment
     */
    private String createTransactionId() {
        return "helloplushies" + UUID.randomUUID();
    }

    /**
     * Generates a fake refund transaction id for simulated refunds
     */
    private String createRefundTransactionId() {
        return "byeplushies" + UUID.randomUUID();
    }
}
