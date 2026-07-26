package com.jade.inventoryservice.redis;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Service for caching product data in Redis
 */
@Service
public class ProductCacheService {

    private static final String PRODUCT_KEY_PREFIX = "product:";

    // RedisTemplate for caching product data in Redis
    @Autowired(required = false)
    private RedisTemplate<String, String> redisTemplate;

    /**
     * Removes a product from the cache
     */
    public void removeProduct(Long productId) {
        if (redisTemplate == null) {
            return;
        }
        redisTemplate.delete(PRODUCT_KEY_PREFIX + productId);
    }
}
