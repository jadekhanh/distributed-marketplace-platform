package com.jade.cartservice.internal;

import java.math.BigDecimal;

public record CartItemResponse(
        Long productId,
        String productName,
        Integer quantity,
        BigDecimal unitPrice,
        Long sellerProfileId,
        Long cartItemId,
        Long revision) {
}
