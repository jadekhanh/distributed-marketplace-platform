package com.jade.sellerservice.internal;

public record SellerProfileResponse(Long id, Long userId, String storeName, boolean active) {
}
