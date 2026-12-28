package com.jade.cartservice.cart;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import java.time.LocalDateTime;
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

    // Every writer of a cart first locks its row, so mutations and checkout clearing run one at a time.
    @Modifying
    @Query(value = "INSERT INTO carts (user_id, updated_at) VALUES (:userId, :now)"
            + " ON DUPLICATE KEY UPDATE user_id = user_id", nativeQuery = true)
    void insertIfAbsent(@Param("userId") Long userId, @Param("now") LocalDateTime now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Cart c where c.userId = :userId")
    Optional<Cart> findByUserIdForUpdate(@Param("userId") Long userId);

    // Both match the row only as it was checked out. The revision bump stops a second checkout of the same units
    // from taking units the buyer added afterwards.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update CartItem i set i.quantity = i.quantity - :ordered, i.revision = i.revision + 1"
            + " where i.id = :itemId and i.revision = :revision and i.quantity > :ordered"
            + " and i.cart.id in (select c.id from Cart c where c.userId = :userId)")
    int reduceCheckedOut(@Param("userId") Long userId, @Param("itemId") Long itemId,
            @Param("revision") long revision, @Param("ordered") int ordered);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from CartItem i where i.id = :itemId and i.revision = :revision and i.quantity <= :ordered"
            + " and i.cart.id in (select c.id from Cart c where c.userId = :userId)")
    int deleteCheckedOut(@Param("userId") Long userId, @Param("itemId") Long itemId,
            @Param("revision") long revision, @Param("ordered") int ordered);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Cart c set c.updatedAt = :now where c.userId = :userId")
    void touch(@Param("userId") Long userId, @Param("now") LocalDateTime now);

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
