package com.jade.cartservice.redis;

/**
 * Cart item snapshot stored inside cart cache JSON: the persisted item id, product and quantity.
 */
public record CartItemCacheSnapshot(
                Long id,
                Long productId,
                Integer quantity) {
}
