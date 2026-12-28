package com.jade.cartservice.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.cartservice.cart.CartRepository;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.ProductUpdatedEvent;

@Component
public class ProductUpdatedConsumer {

    private static final String GROUP_PRODUCT_UPDATED = "cart-service-product-updated";

    private final CartRepository cartRepository;
    private final CartCacheService cartCacheService;

    public ProductUpdatedConsumer(CartRepository cartRepository, CartCacheService cartCacheService) {
        this.cartRepository = cartRepository;
        this.cartCacheService = cartCacheService;
    }

    @KafkaListener(topics = KafkaTopics.PRODUCT_UPDATED, groupId = GROUP_PRODUCT_UPDATED)
    public void handleProductUpdated(ProductUpdatedEvent event) {
        // no idempotency marker: evicting twice is harmless, and keyed by product a marker would drop later updates
        cartRepository.findUserIdsByProductId(event.productId())
                .forEach(cartCacheService::removeCart);
    }
}
