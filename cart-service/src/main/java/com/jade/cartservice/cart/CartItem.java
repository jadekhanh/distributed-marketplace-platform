package com.jade.cartservice.cart;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

@Entity
@Table(name = "cart_items")
public class CartItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * The cart this item belongs to
     *
     * @ManyToOne = many cart items belong to one cart
     * FetchType.LAZY = load the cart only when it is actually accessed
     * JoinColumn = this row stores cart_id as the foreign key
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cart_id", nullable = false)
    private Cart cart;

    @Column(name = "product_id", nullable = false)
    private Long productId;

    @Column(nullable = false)
    private Integer quantity;

    @Column(nullable = false)
    private long revision;

    public CartItem() {
    }

    public CartItem(Long productId, Integer quantity) {
        this.productId = productId;
        this.quantity = quantity;
    }

    /** Rebuilds an item that already exists in the database (used only when reading the Redis cache). */
    public static CartItem restored(Long id, Long productId, Integer quantity) {
        CartItem item = new CartItem(productId, quantity);
        item.id = id;
        return item;
    }

    public Long getId() {
        return id;
    }

    public Long getProductId() {
        return productId;
    }

    public Integer getQuantity() {
        return quantity;
    }

    public Cart getCart() {
        return cart;
    }

    public void setCart(Cart cart) {
        this.cart = cart;
    }

    public void setQuantity(Integer quantity) {
        this.quantity = quantity;
    }

    public long getRevision() {
        return revision;
    }

    /**
     * The buyer states a new total for this row. A checkout taken before this no longer removes anything from it.
     * Adding more units uses {@link #setQuantity} instead: the checked-out units are still in the row.
     */
    public void replaceQuantity(int newQuantity) {
        if (quantity != newQuantity) {
            quantity = newQuantity;
            revision++;
        }
    }
}
