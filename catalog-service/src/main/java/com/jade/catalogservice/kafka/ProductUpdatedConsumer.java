package com.jade.catalogservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.catalogservice.kafka.idempotency.KafkaIdempotencyService;
import com.jade.catalogservice.redis.ProductCacheService;
import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.ProductUpdatedEvent;

@Component
public class ProductUpdatedConsumer {

    private static final String GROUP_PRODUCT_UPDATED = "catalog-service-product-updated";

    private final ProductCacheService productCacheService;
    private final KafkaIdempotencyService idempotencyService;

    public ProductUpdatedConsumer(ProductCacheService productCacheService,
            KafkaIdempotencyService idempotencyService) {
        this.productCacheService = productCacheService;
        this.idempotencyService = idempotencyService;
    }

    @KafkaListener(topics = KafkaTopics.PRODUCT_UPDATED, groupId = GROUP_PRODUCT_UPDATED)
    public void handleProductUpdated(ProductUpdatedEvent event) {
        idempotencyService.runOnce(GROUP_PRODUCT_UPDATED,
                KafkaEventKeys.productEvent(KafkaTopics.PRODUCT_UPDATED, event.productId()),
                () -> productCacheService.removeProduct(event.productId()));
    }
}
