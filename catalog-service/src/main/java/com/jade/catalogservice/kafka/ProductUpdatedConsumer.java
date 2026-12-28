package com.jade.catalogservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.catalogservice.redis.ProductCacheService;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.ProductUpdatedEvent;

@Component
public class ProductUpdatedConsumer {

    private static final String GROUP_PRODUCT_UPDATED = "catalog-service-product-updated";

    private final ProductCacheService productCacheService;

    public ProductUpdatedConsumer(ProductCacheService productCacheService) {
        this.productCacheService = productCacheService;
    }

    @KafkaListener(topics = KafkaTopics.PRODUCT_UPDATED, groupId = GROUP_PRODUCT_UPDATED)
    public void handleProductUpdated(ProductUpdatedEvent event) {
        // no idempotency marker: evicting twice is harmless, and keyed by product a marker would drop later updates
        productCacheService.removeProduct(event.productId());
    }
}
