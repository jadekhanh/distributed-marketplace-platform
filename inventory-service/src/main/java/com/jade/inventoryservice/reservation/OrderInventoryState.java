package com.jade.inventoryservice.reservation;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Per-order lock row and facts that reservation rows cannot express (nothing reserved, cancelled early). */
@Entity
@Table(name = "order_inventory_state")
public class OrderInventoryState {

    @Id
    @Column(name = "order_id")
    private Long orderId;

    @Column(name = "reservation_decided", nullable = false)
    private boolean reservationDecided;

    @Column(nullable = false)
    private boolean cancelled;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected OrderInventoryState() {
    }

    public boolean isReservationDecided() {
        return reservationDecided;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public void decideReservation() {
        this.reservationDecided = true;
    }

    public void cancel() {
        this.cancelled = true;
    }
}
