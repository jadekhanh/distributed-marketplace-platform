package com.jade.cartservice.redis;

import java.util.List;

import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;

/**
 * JSON-friendly cart shape stored in Redis cache
 *
 * Keeps only cart id, user id, and item product/quantity snapshots
 * so cached data does not depend on JPA entity relationships
 */
public record CartCacheSnapshot(
        Long id,
        Long userId,
        List<CartItemCacheSnapshot> items) {

    /**
     * Builds a cache snapshot from a Cart entity before writing to Redis
     */
    public static CartCacheSnapshot from(Cart cart) {
        return new CartCacheSnapshot(
                cart.getId(),
                cart.getUserId(),
                cart.getItems().stream()
                        .map(item -> new CartItemCacheSnapshot(item.getProductId(), item.getQuantity()))
                        .toList());
    }

    /**
     * Rebuilds a Cart object from cached JSON after reading from Redis
     */
    public Cart toCart(Long userId) {
        Cart cart = new Cart(userId);
        cart.setId(id);

        for (CartItemCacheSnapshot itemSnapshot : items) {
            cart.addItem(new CartItem(itemSnapshot.productId(), itemSnapshot.quantity()));
        }

        return cart;
    }
}
