package com.jade.inventoryservice.internal;

public record ValidateStockRequest(Long productId, Integer quantity) {
}
