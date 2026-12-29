package com.jade.catalogservice.redis;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductImage;

/**
 * Lightweight product snapshot stored in Redis
 */
public record ProductCacheSnapshot(
        Long id,
        String name,
        String description,
        BigDecimal price,
        Integer quantity,
        Long categoryId,
        String categoryName,
        Long sellerId,
        List<Image> images) {

    /** Stored addresses and object keys only. Presigned URLs are made after the cache is read. */
    public record Image(Long id, String url, String objectKey) {
    }

    /**
     * Builds a cache snapshot from a product entity
     */
    public static ProductCacheSnapshot from(Product product) {
        return new ProductCacheSnapshot(
                product.getId(),
                product.getName(),
                product.getDescription(),
                product.getPrice(),
                product.getQuantity(),
                product.getCategory().getId(),
                product.getCategory().getName(),
                product.getSellerId(),
                product.getImages().stream()
                        .map(i -> new Image(i.getId(), Objects.requireNonNull(i.getUrl()), i.getObjectKey()))
                        .toList());
    }

    /**
     * Rebuilds a product entity from cached data
     */
    public Product toProduct() {
        Category category = new Category(categoryName, "");
        category.setId(categoryId);

        Product product = new Product(sellerId, name, description, category, price, quantity);
        product.setId(id);

        for (Image cached : images) {
            ProductImage image = cached.objectKey() == null ? new ProductImage(product, cached.url())
                    : ProductImage.managed(product, cached.url(), cached.objectKey());
            image.id = cached.id();
            product.addImage(image);
        }

        return product;
    }
}
