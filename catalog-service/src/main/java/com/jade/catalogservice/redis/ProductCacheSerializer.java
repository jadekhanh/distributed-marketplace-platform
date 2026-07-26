package com.jade.catalogservice.redis;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.catalogservice.product.Product;

/**
 * Converts products to and from Redis cache JSON
 */
@Service
public class ProductCacheSerializer {

    // JSON converter: used to convert Java objects to JSON and vice versa
    private final ObjectMapper objectMapper;

    /**
     * Constructor
     */
    public ProductCacheSerializer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Serializes a product into JSON for Redis storage
     */
    public String serialize(Product product) {
        try {
            // convert product to snapshot and then to JSON
            // pass snapshot because we only need to store product id, name, description,
            // price, quantity, category id, category name, seller profile id, store name,
            // and image URLs
            return objectMapper.writeValueAsString(ProductCacheSnapshot.from(product));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize product for cache: " + product.getId(), e);
        }
    }

    /**
     * Deserializes a product from Redis cache JSON
     */
    public Product deserialize(String productJson) {
        try {
            // read product JSON from Redis cache and convert it to ProductCacheSnapshot
            ProductCacheSnapshot snapshot = objectMapper.readValue(productJson, ProductCacheSnapshot.class);

            // rebuild product from snapshot and return it
            return snapshot.toProduct();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize product cache JSON", e);
        }
    }
}
