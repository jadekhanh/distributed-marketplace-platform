package com.jade.cartservice.redis;

import java.util.Optional;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.cartservice.cart.Cart;

/**
 * Serializes and deserializes the Cart object to and from JSON for Redis
 * caching
 */
@Service
public class CartCacheSerializer {

    // Jackson ObjectMapper for JSON serialization/deserialization
    private final ObjectMapper objectMapper;

    public CartCacheSerializer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Serializes the Cart object to a JSON string for Redis caching
     */
    public String serialize(Cart cart) {
        try {
            return objectMapper.writeValueAsString(CartCacheSnapshot.from(cart));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize cart for cache: " + cart.getId(), e);
        }
    }

    /**
     * Deserializes a cached cart for the given owner. Returns empty for anything that is not a
     * compatible, complete snapshot of that user's cart (corrupt JSON, an older cache format, another
     * user's data); the caller then reloads from MySQL and overwrites the entry.
     */
    public Optional<Cart> deserialize(String cartJson, Long userId) {
        try {
            return objectMapper.readValue(cartJson, CartCacheSnapshot.class).toCart(userId);
        } catch (JsonProcessingException | RuntimeException e) {
            return Optional.empty();
        }
    }
}
