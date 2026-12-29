package com.jade.catalogservice.redis;

import java.time.Duration;
import java.util.List;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

/**
 * Handles Redis-caching for product-related data to avoid repeatedly querying MySQL for frequently viewed products
 * 
 * Note:
 * EV has 2 common uses:
 * 1. Caching: this project
 * 2: Distributed locking / coordination: my EV project
 * 
 * With Redis, for a product that is recently viewed, subsequent requests touch MySQL 
 * 
 * Flow:
 * request data
 * if cache exists in Redis -> return
 * if not -> go to MySQL -> then save into Redis -> return
 */
@Service
public class ProductCacheService {


    // "product:v2:" + productId. The version changes with the snapshot format, so that a release never reads
    // another release's entries (also after a rollback).
    private static final String PRODUCT_KEY_PREFIX = "product:v2:";
    // TTL = time to live = Redis deletes the cache entry after 30 minutes
    private static final Duration PRODUCT_CACHE_TTL = Duration.ofMinutes(30);
    // Spring helper class talking to Redis
    private final RedisTemplate<String, String> redisTemplate;

    // Every invalidation bumps a per-entry generation. A reader notes it before loading from the database and may
    // only fill the cache if it is unchanged, so a read that overlapped a write cannot put the old value back.
    private static final Duration GENERATION_TTL = Duration.ofHours(1);
    private static final RedisScript<Long> PUT_IF_CURRENT = RedisScript.of(
            "if (redis.call('get', KEYS[2]) or '0') == ARGV[1] then "
                    + "redis.call('set', KEYS[1], ARGV[2], 'PX', ARGV[3]) return 1 end return 0",
            Long.class);
    private static final RedisScript<Long> INVALIDATE = RedisScript.of(
            "redis.call('incr', KEYS[2]) redis.call('pexpire', KEYS[2], ARGV[1]) return redis.call('del', KEYS[1])",
            Long.class);

    /**
     * Constructor
     */
    public ProductCacheService(RedisTemplate<String, String> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Stores product JSON in Redis only for 30 minutes
     */
    public void cacheProduct(@NonNull Long productId, @NonNull String productJson) {
        // build product key
        String key = PRODUCT_KEY_PREFIX + productId;

        // store cached product JSON (product value) into Redis only for 30 minutes
        redisTemplate.opsForValue().set(key, productJson, PRODUCT_CACHE_TTL);
    }

    /**
     * Gets cached product JSON from Redis
     */
    public String getCachedProduct(Long productId) {
        // build product key
        String key = PRODUCT_KEY_PREFIX + productId;

        // get cached product JSON from Redis
        return redisTemplate.opsForValue().get(key);
    }

    /**
     * Remove product from Redis cache when product is updated or deleted
     */
    public void removeProduct(Long productId) {
        redisTemplate.execute(INVALIDATE, keys(productId), String.valueOf(GENERATION_TTL.toMillis()));
    }

    /** Read before loading from the database, then pass to {@link #cacheProductIfCurrent}. */
    public String generation(Long productId) {
        String generation = redisTemplate.opsForValue().get(keys(productId).get(1));
        return generation == null ? "0" : generation;
    }

    /** Stores the value unless the entry was invalidated since {@code generation} was read. */
    public void cacheProductIfCurrent(Long productId, String json, String generation) {
        redisTemplate.execute(PUT_IF_CURRENT, keys(productId), generation, json, String.valueOf(PRODUCT_CACHE_TTL.toMillis()));
    }

    private static List<String> keys(Long productId) {
        return List.of(PRODUCT_KEY_PREFIX + productId, PRODUCT_KEY_PREFIX + productId + ":generation");
    }
    
}
