package com.jade.cartservice.redis;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;

/**
 * JSON-friendly cart shape stored in Redis cache. It carries everything the API returns: the cart id,
 * owner, persisted timestamp and, per item, the persisted item id, product and quantity. Entries
 * without the current {@link #VERSION} (written by older releases, which lacked item ids and the
 * timestamp) or with missing fields are rejected by {@link #toCart}, so the caller treats them as a miss.
 */
public record CartCacheSnapshot(
        Integer version,
        Long id,
        Long userId,
        String updatedAt,
        List<CartItemCacheSnapshot> items) {

    public static final int VERSION = 2;

    /** Builds a cache snapshot from a persisted Cart entity before writing to Redis. */
    public static CartCacheSnapshot from(Cart cart) {
        return new CartCacheSnapshot(
                VERSION,
                cart.getId(),
                cart.getUserId(),
                cart.getUpdatedAt().toString(),
                cart.getItems().stream()
                        .map(item -> new CartItemCacheSnapshot(item.getId(), item.getProductId(), item.getQuantity()))
                        .toList());
    }

    /**
     * Rebuilds the Cart for the given owner, or empty if the entry is incompatible (old version, missing
     * ids or timestamp, unparsable timestamp) or belongs to another user.
     */
    public Optional<Cart> toCart(Long expectedUserId) {
        if (version == null || version != VERSION || id == null || updatedAt == null || items == null
                || userId == null || !userId.equals(expectedUserId)) {
            return Optional.empty();
        }
        LocalDateTime timestamp;
        try {
            timestamp = LocalDateTime.parse(updatedAt);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        Cart cart = Cart.restored(id, userId, timestamp);
        for (CartItemCacheSnapshot item : items) {
            if (item == null || item.id() == null || item.productId() == null || item.quantity() == null) {
                return Optional.empty();
            }
            cart.restoreItem(CartItem.restored(item.id(), item.productId(), item.quantity()));
        }
        return Optional.of(cart);
    }
}
