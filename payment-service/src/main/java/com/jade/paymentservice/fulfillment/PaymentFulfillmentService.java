package com.jade.paymentservice.fulfillment;

import java.util.UUID;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;
import com.jade.paymentservice.kafka.PaymentEventProducer;
import com.jade.paymentservice.payment.OrderPaymentState;
import com.jade.paymentservice.payment.OrderPaymentStateRepository;
import com.jade.paymentservice.payment.Payment;
import com.jade.paymentservice.payment.PaymentProvider;
import com.jade.paymentservice.payment.PaymentRepository;
import com.jade.paymentservice.payment.PaymentStatus;

import jakarta.transaction.Transactional;

@Service
public class PaymentFulfillmentService {

    private final PaymentRepository paymentRepository;
    private final OrderPaymentStateRepository stateRepository;
    private final PaymentProvider paymentProvider;
    private final PaymentEventProducer paymentEventProducer;

    public PaymentFulfillmentService(
            PaymentRepository paymentRepository,
            OrderPaymentStateRepository stateRepository,
            PaymentProvider paymentProvider,
            PaymentEventProducer paymentEventProducer) {
        this.paymentRepository = paymentRepository;
        this.stateRepository = stateRepository;
        this.paymentProvider = paymentProvider;
        this.paymentEventProducer = paymentEventProducer;
    }

    /**
     * Simulates payment after inventory is reserved and records PAYMENT_PROCESSED or PAYMENT_FAILED. Nothing is
     * charged for an order that is already cancelled. Infrastructure errors propagate: they are not declines.
     */
    @Transactional
    public void processPaymentForOrder(@NonNull InventoryReservedEvent event) {
        OrderPaymentState state = lock(event.orderId());
        if (state.isCancelled() || paymentRepository.existsByOrderId(event.orderId())) {
            return;
        }

        PaymentProvider.Charge charge = paymentProvider.charge(event.orderId(), event.totalAmount());
        Payment payment = new Payment(event.orderId(), event.totalAmount());

        if (charge.approved()) {
            payment.markCompleted(charge.transactionId());
            Payment saved = paymentRepository.save(payment);
            paymentEventProducer.publishPaymentProcessed(new PaymentProcessedEvent(
                    saved.getId(), saved.getOrderId(), event.buyerId(), saved.getTotalAmount()));
        } else {
            payment.markFailed();
            paymentRepository.save(payment);
            paymentEventProducer.publishPaymentFailed(
                    new PaymentFailedEvent(event.orderId(), event.buyerId(), charge.declineReason()));
        }
    }

    /**
     * Refunds a completed payment of a cancelled order, or, if there is none yet, prevents one.
     */
    @Transactional
    public void refundPaymentForOrderIfExists(@NonNull Long orderId) {
        lock(orderId).cancel();
        paymentRepository.findByOrderId(orderId)
                .filter(payment -> payment.getStatus() == PaymentStatus.COMPLETED)
                .ifPresent(payment -> payment.markRefunded(createRefundTransactionId()));
    }

    private OrderPaymentState lock(Long orderId) {
        stateRepository.createIfAbsent(orderId);
        return stateRepository.findForUpdate(orderId).orElseThrow();
    }

    /**
     * Generates a fake refund transaction id for simulated refunds
     */
    private String createRefundTransactionId() {
        return "byeplushies" + UUID.randomUUID();
    }
}
