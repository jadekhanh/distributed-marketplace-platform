package com.jade.paymentservice.payment;

import java.math.BigDecimal;

/**
 * The charge decision. A decline is a normal result; any exception means the outcome is unknown and the event is
 * retried. Only a simulated provider exists: a real one would additionally need an idempotency key and must not be
 * called inside a database transaction.
 */
public interface PaymentProvider {

    record Charge(boolean approved, String transactionId, String declineReason) {

        public static Charge approved(String transactionId) {
            return new Charge(true, transactionId, null);
        }

        public static Charge declined(String reason) {
            return new Charge(false, null, reason);
        }
    }

    Charge charge(Long orderId, BigDecimal amount);
}
