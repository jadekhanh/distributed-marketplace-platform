package com.jade.marketplace.client;

import java.math.BigDecimal;

public record CartItemDto(
                Long productId,
                String productName,
                Integer quantity,
                BigDecimal unitPrice,
                Long sellerProfileId) {
}
