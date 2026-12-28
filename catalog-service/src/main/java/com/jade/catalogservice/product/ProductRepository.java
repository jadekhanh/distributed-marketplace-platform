package com.jade.catalogservice.product;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * A custom JPA repository for Product entities
 * MySQL database access layer for Product entities
 * 
 * Note:
 * Product class = Java representation of "products" table
 * Product repository = tool to search, delete, edit "products" table in MySQL
 */
public interface ProductRepository extends JpaRepository<Product, Long> {

    /**
     * open-in-view is false: GraphQL resolves Product.category and Product.images after the service call has
     * returned, so every list query used by a GraphQL resolver loads them up front (@EntityGraph).
     */
    @Override
    @EntityGraph(attributePaths = { "category", "images" })
    List<Product> findAll();

    /**
     * Finds all products in a category
     * 
     * Even though there's no implementation to this function, JPA knows that we're
     * looking for products by category id by reading method name
     */
    @EntityGraph(attributePaths = { "category", "images" })
    List<Product> findByCategoryId(Long id);

    /**
     * Finds all products owned by a seller profile
     * 
     * Even though there's no implementation to this function, JPA knows that we're
     * looking for products by seller id by reading method name
     */
    @EntityGraph(attributePaths = { "category", "images" })
    List<Product> findBySellerId(Long sellerId);

    /**
     * Searches product names containing a keyword
     * 
     * Even though there's no implementation to this function, JPA knows that we're
     * searching product names by reading method name
     */
    @EntityGraph(attributePaths = { "category", "images" })
    List<Product> findByNameContainingIgnoreCase(String keyword);

    /**
     * Finds a product with category and images loaded for caching
     * 
     * Uses LEFT JOIN because a product may have zero images and should still be
     * returned
     * 
     * Note:
     * Product uses FetchType.LAZY for related data
     * Without JOIN FETCH, loading product details or serializing to Redis would
     * trigger extra queries
     * 
     * SELECT DISTINCT p -> return one Product row even when multiple images would
     * duplicate rows
     * LEFT JOIN FETCH p.category -> load category in the same query
     * LEFT JOIN FETCH p.images -> load all product images in the same query
     * WHERE p.id = :id -> filter to one product by id
     */
    @Query("SELECT DISTINCT p FROM Product p "
            + "LEFT JOIN FETCH p.category "
            + "LEFT JOIN FETCH p.images "
            + "WHERE p.id = :id")
    Optional<Product> findByIdWithDetails(@Param("id") Long id);
}
