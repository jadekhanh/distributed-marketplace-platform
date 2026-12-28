package com.jade.cartservice.redis;

import java.time.Duration;
import java.util.List;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import io.micrometer.common.lang.NonNull;


/**
 * Handles Redis caching for cart-related data
 * 
 * Customers might want to retrieve cart multiple times before checking out
 * 
 * Note:
 * EV has 2 common uses:
 * 1. Caching: this project
 * 2: Distributed locking / coordination: my EV project
 * 
 * With Redis, for a cart that is recently viewed, subsequent requests touch MySQL 
 * 
 * Flow:
 * request data
 * if cache exists in Redis -> return
 * if not -> go to MySQL -> then save into Redis -> return
 */
@Service
public class CartCacheService {
    
    // cart key for specific user "cart:user:" + userId (e.g., cart:user:1)
    private static final String CART_KEY_PREFIX = "cart:user:";
    // TTL = time to live = Redis deletes the cache entry after 30 minutes
    private static final Duration CART_CACHE_TTL = Duration.ofMinutes(30);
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
    public CartCacheService(RedisTemplate<String, String> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Stores cart JSON in Redis only after 30 minutes
     */
    public void cacheCart(@NonNull Long cartId, @NonNull String cartJson) {
        // build cart key
        String key = CART_KEY_PREFIX + cartId;

        // store cached cart JSON (cart value) into Redis only for 30 minutes
        redisTemplate.opsForValue().set(key, cartJson, CART_CACHE_TTL);
    }

    /**
     * Gets cached cart JSON from Redis
     */
    public String getCachedCart(Long cartId) {
        // build cart key
        String key = CART_KEY_PREFIX + cartId;

        // get cached cart JSON from Redis
        return redisTemplate.opsForValue().get(key);
    }

    /**
     * Remove cart from Redis cache when cart is updated or deleted
     */
    public void removeCart(Long cartId) {
        redisTemplate.execute(INVALIDATE, keys(cartId), String.valueOf(GENERATION_TTL.toMillis()));
    }

    /** Read before loading from the database, then pass to {@link #cacheCartIfCurrent}. */
    public String generation(Long cartId) {
        String generation = redisTemplate.opsForValue().get(keys(cartId).get(1));
        return generation == null ? "0" : generation;
    }

    /** Stores the value unless the entry was invalidated since {@code generation} was read. */
    public void cacheCartIfCurrent(Long cartId, String json, String generation) {
        redisTemplate.execute(PUT_IF_CURRENT, keys(cartId), generation, json, String.valueOf(CART_CACHE_TTL.toMillis()));
    }

    private static List<String> keys(Long cartId) {
        return List.of(CART_KEY_PREFIX + cartId, CART_KEY_PREFIX + cartId + ":generation");
    }

}
