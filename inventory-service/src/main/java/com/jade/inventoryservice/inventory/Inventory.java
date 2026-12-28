package com.jade.inventoryservice.inventory;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "inventory")
public class Inventory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "product_id", nullable = false, unique = true)
    private Long productId;

    @Column(nullable = false)
    private Integer availableQuantity;

    @Column(nullable = false)
    private Integer reservedQuantity;

    @Column(nullable = false)
    private LocalDateTime updatedAt;

    public Inventory() {
    }

    public Long getId() {
        return id;
    }

    public Long getProductId() {
        return productId;
    }

    public Integer getAvailableQuantity() {
        return availableQuantity;
    }

    public Integer getReservedQuantity() {
        return reservedQuantity;
    }

    public boolean canReserve(Integer quantity) {
        return availableQuantity - reservedQuantity >= quantity;
    }

    public void makeReservation(Integer quantity) {
        this.reservedQuantity += quantity;
        this.updatedAt = LocalDateTime.now();
    }

    public void confirmReservation(Integer quantity) {
        this.availableQuantity -= quantity;
        this.reservedQuantity -= quantity;
        this.updatedAt = LocalDateTime.now();
    }

    public void releaseReservation(Integer quantity) {
        this.reservedQuantity -= quantity;
        if (this.reservedQuantity < 0) {
            this.reservedQuantity = 0;
        }
        this.updatedAt = LocalDateTime.now();
    }

    /** Returns units of a confirmed sale to stock after the order is cancelled. */
    public void restock(Integer quantity) {
        this.availableQuantity += quantity;
        this.updatedAt = LocalDateTime.now();
    }

    public void setProductId(Long productId) {
        this.productId = productId;
    }

    public void setAvailableQuantity(Integer availableQuantity) {
        this.availableQuantity = availableQuantity;
    }

    public void setReservedQuantity(Integer reservedQuantity) {
        this.reservedQuantity = reservedQuantity;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
