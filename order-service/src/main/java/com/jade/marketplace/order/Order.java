package com.jade.marketplace.order;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import com.jade.marketplace.shipping.ShippingAddress;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;

@Entity
@Table(name = "orders")
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "buyer_id", nullable = false)
    private Long buyerId;

    /**
     * Line items in this order (product snapshots saved at checkout)
     *
     * @OneToMany = one order has many order items
     * mappedBy = OrderItem owns the foreign key back to this order
     * CascadeType.ALL = saving/deleting the order also saves/deletes its items
     * orphanRemoval = removing an item from the list deletes it from the database
     */
    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<OrderItem> items = new ArrayList<>();

    /**
     * Delivery address chosen when the order was placed
     *
     * @ManyToOne = many orders can share the same saved shipping address
     * FetchType.LAZY = load the address only when it is actually accessed
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "shipping_address_id")
    private ShippingAddress shippingAddress;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @Column(nullable = false, precision = 10, scale = 2)
    private BigDecimal totalAmount;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    public Order() {
    }

    public Order(Long buyerId, BigDecimal totalAmount) {
        this.buyerId = buyerId;
        this.totalAmount = totalAmount;
        this.status = OrderStatus.PENDING;
        this.createdAt = LocalDateTime.now();
    }

    public void addItem(OrderItem item) {
        items.add(item);
        item.setOrder(this);
    }

    public Long getId() {
        return id;
    }

    public Long getBuyerId() {
        return buyerId;
    }

    /** The viewing seller's own progress; only a {@link #viewFor seller's view} has it. */
    @Transient
    private FulfillmentStatus fulfillmentStatus;

    public FulfillmentStatus getFulfillmentStatus() {
        return fulfillmentStatus;
    }

    /**
     * This order as one seller may see it: their own lines, and a total of those lines only. The copy is for a
     * response and is never saved. For an order with a single seller it equals the order.
     */
    Order viewFor(Long sellerProfileId, FulfillmentStatus progress) {
        Order view = new Order();
        view.id = id;
        view.buyerId = buyerId;
        view.status = status;
        view.createdAt = createdAt;
        view.shippingAddress = shippingAddress;
        view.fulfillmentStatus = progress;
        items.stream().filter(item -> item.getSellerProfileId().equals(sellerProfileId))
                .forEach(item -> view.items.add(item.copyInto(view)));
        view.totalAmount = view.items.size() == items.size() ? totalAmount
                : view.items.stream().map(item -> item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity())))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
        return view;
    }

    public List<OrderItem> getItems() {
        return items;
    }

    public void setShippingAddress(ShippingAddress shippingAddress) {
        this.shippingAddress = shippingAddress;
    }

    public ShippingAddress getShippingAddress() {
        return shippingAddress;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public void setStatus(OrderStatus status) {
        this.status = status;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
