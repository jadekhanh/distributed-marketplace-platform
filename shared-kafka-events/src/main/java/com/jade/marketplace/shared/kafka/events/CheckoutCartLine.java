package com.jade.marketplace.shared.kafka.events;

/**
 * One cart row as it was when checkout read it. {@code revision} changes whenever the buyer sets the row's quantity
 * or a checkout takes units out of it, so a consumer can tell whether the row is still the one that was checked out.
 */
public record CheckoutCartLine(Long cartItemId, Long productId, Long revision, Integer quantity) {
}
