package com.jade.paymentservice.payment;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Approves every charge, unless {@code payment.simulator.decline-above} is set, in which case larger amounts are
 * declined (used to exercise the failure path; unset by default).
 */
@Component
public class SimulatedPaymentProvider implements PaymentProvider {

    private final BigDecimal declineAbove;

    public SimulatedPaymentProvider(@Value("${payment.simulator.decline-above:#{null}}") BigDecimal declineAbove) {
        this.declineAbove = declineAbove;
    }

    @Override
    public Charge charge(Long orderId, BigDecimal amount) {
        if (declineAbove != null && amount.compareTo(declineAbove) > 0) {
            return Charge.declined("Declined by the payment simulator");
        }
        return Charge.approved("helloplushies" + UUID.randomUUID());
    }
}
