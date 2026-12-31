package com.jade.marketplace.order;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * One seller's part of an order. Written only while the order row is locked (or by the checkout that creates the
 * order), so it needs no lock of its own.
 */
@Entity
@Table(name = "order_fulfillments", uniqueConstraints = @UniqueConstraint(columnNames = { "order_id",
        "seller_profile_id" }))
public class OrderFulfillment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false)
    private Long orderId;

    @Column(name = "seller_profile_id", nullable = false)
    private Long sellerProfileId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private FulfillmentStatus status;

    @Column(name = "shipped_at")
    private LocalDateTime shippedAt;

    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;

    protected OrderFulfillment() {
    }

    public OrderFulfillment(Long orderId, Long sellerProfileId, FulfillmentStatus status) {
        this.orderId = orderId;
        this.sellerProfileId = sellerProfileId;
        this.status = status;
    }

    public Long getOrderId() {
        return orderId;
    }

    public Long getSellerProfileId() {
        return sellerProfileId;
    }

    public FulfillmentStatus getStatus() {
        return status;
    }

    /** Catches the row up with the order's status, without inventing a time for it. */
    void reconcile(OrderStatus order) {
        status = FulfillmentStatus.of(status, order);
    }

    void ship() {
        status = FulfillmentStatus.SHIPPED;
        shippedAt = LocalDateTime.now();
    }

    void deliver() {
        status = FulfillmentStatus.DELIVERED;
        deliveredAt = LocalDateTime.now();
    }
}
