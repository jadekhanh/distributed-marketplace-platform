package com.jade.cartservice.redis;

/**
 * Cart item snapshot stored inside cart cache JSON
 */
public record CartItemCacheSnapshot(
                Long productId,
                Integer quantity) {
}
