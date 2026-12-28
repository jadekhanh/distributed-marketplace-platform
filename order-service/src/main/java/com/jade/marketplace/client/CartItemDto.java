package com.jade.marketplace.client;

import java.math.BigDecimal;

public record CartItemDto(
                Long productId,
                String productName,
                Integer quantity,
                BigDecimal unitPrice,
                Long sellerProfileId,
                Long cartItemId,
                Long revision) {

        public CartItemDto(Long productId, String productName, Integer quantity, BigDecimal unitPrice,
                        Long sellerProfileId) {
                this(productId, productName, quantity, unitPrice, sellerProfileId, null, null);
        }
}
