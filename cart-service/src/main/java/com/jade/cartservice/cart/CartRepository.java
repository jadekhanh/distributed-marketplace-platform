package com.jade.cartservice.cart;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * A custom JPA repository for Cart entities
 * MySQL database access layer for Cart entities
 * 
 * Note:
 * Cart class = Java representation of "carts" table
 * Cart repository = tool to search, delete, edit "carts" table in MySQL
 */
public interface CartRepository extends JpaRepository<Cart, Long> {

    /**
     * Finds the cart owned by a user with cart items loaded for caching
     * 
     * @EntityGraph loads cart items in one query instead of lazy-loading them later
     * 
     *              Optional to indicate there might or might not be a cart for this
     *              user
     *              Use Optional to avoid NullPointerException error and just go
     *              straight to ResourceNotFoundException
     * 
     *              Even though there's no implementation to this function, JPA
     *              knows that we're
     *              looking for a cart by user id by reading method name
     */
    @EntityGraph(attributePaths = { "items" })
    Optional<Cart> findByUserId(Long userId);

    @Query("SELECT DISTINCT c.userId FROM Cart c JOIN c.items i WHERE i.productId = :productId")
    List<Long> findUserIdsByProductId(@Param("productId") Long productId);
}
