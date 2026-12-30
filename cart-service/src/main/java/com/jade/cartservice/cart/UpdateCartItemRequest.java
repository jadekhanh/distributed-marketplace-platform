package com.jade.cartservice.cart;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Data required to request update cart item
 */
public record UpdateCartItemRequest (

    @NotNull(message = "Product id is required")
    Long productId,

    @NotNull(message = "Product quantity is required")
    @Min(value = 1, message = "Quantity must be at least 1")
    Integer quantity
    
) {}
