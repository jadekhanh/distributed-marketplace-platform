package com.jade.cartservice.redis;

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
     * Deserializes the Cart object from a JSON string
     */
    public Cart deserialize(String cartJson, Long userId) {
        try {
            CartCacheSnapshot snapshot = objectMapper.readValue(cartJson, CartCacheSnapshot.class);
            return snapshot.toCart(userId);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize cart cache JSON", e);
        }
    }
}
