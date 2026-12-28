package com.jade.marketplace.order.idempotency;

import java.io.Serializable;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

/** A buyer's checkout attempt and, once committed, the order it created. */
@Entity
@Table(name = "checkout_requests")
@IdClass(CheckoutRequest.Key.class)
public class CheckoutRequest {

    public record Key(Long buyerId, String idempotencyKey) implements Serializable {
    }

    @Id
    @Column(name = "buyer_id")
    private Long buyerId;

    @Id
    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", nullable = false, length = 64)
    private String requestFingerprint;

    @Column(name = "order_id")
    private Long orderId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected CheckoutRequest() {
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public Long getOrderId() {
        return orderId;
    }

    public void complete(Long createdOrderId) {
        this.orderId = createdOrderId;
    }
}
