package com.jade.paymentservice.payment;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Per-order lock row; remembers a cancellation even when no payment exists yet. */
@Entity
@Table(name = "order_payment_state")
public class OrderPaymentState {

    @Id
    @Column(name = "order_id")
    private Long orderId;

    @Column(nullable = false)
    private boolean cancelled;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected OrderPaymentState() {
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public void cancel() {
        this.cancelled = true;
    }
}
