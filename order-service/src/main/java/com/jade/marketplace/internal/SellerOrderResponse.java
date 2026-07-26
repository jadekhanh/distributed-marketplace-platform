package com.jade.marketplace.internal;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

public record SellerOrderResponse(
                Long id,
                String status,
                LocalDateTime createdAt,
                List<SellerOrderItemResponse> items) {
}

record SellerOrderItemResponse(
                Long productId,
                String productName,
                Long sellerProfileId,
                Integer quantity,
                BigDecimal unitPrice) {
}
