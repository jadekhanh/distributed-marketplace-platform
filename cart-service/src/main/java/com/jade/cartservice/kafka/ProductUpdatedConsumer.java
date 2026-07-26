package com.jade.cartservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.cartservice.cart.CartRepository;
import com.jade.cartservice.kafka.idempotency.KafkaIdempotencyService;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.ProductUpdatedEvent;

@Component
public class ProductUpdatedConsumer {

    private static final String GROUP_PRODUCT_UPDATED = "cart-service-product-updated";

    private final CartRepository cartRepository;
    private final CartCacheService cartCacheService;
    private final KafkaIdempotencyService idempotencyService;

    public ProductUpdatedConsumer(CartRepository cartRepository, CartCacheService cartCacheService,
            KafkaIdempotencyService idempotencyService) {
        this.cartRepository = cartRepository;
        this.cartCacheService = cartCacheService;
        this.idempotencyService = idempotencyService;
    }

    @KafkaListener(topics = KafkaTopics.PRODUCT_UPDATED, groupId = GROUP_PRODUCT_UPDATED)
    public void handleProductUpdated(ProductUpdatedEvent event) {
        idempotencyService.runOnce(GROUP_PRODUCT_UPDATED,
                KafkaEventKeys.productEvent(KafkaTopics.PRODUCT_UPDATED, event.productId()),
                () -> cartRepository.findUserIdsByProductId(event.productId())
                        .forEach(cartCacheService::removeCart));
    }
}
