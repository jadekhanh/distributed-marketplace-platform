package com.jade.marketplace.order;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jade.marketplace.shipping.ShippingAddress;

import jakarta.persistence.LockModeType;

public interface OrderRepository extends JpaRepository<Order, Long> {

    // Row lock for every status transition: cancel, ship and the event consumers must not overwrite each other.
    // Call before anything else loads the order in the same transaction, or the cached (stale) entity is returned.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") Long id);

    List<Order> findByStatusInAndCreatedAtBeforeOrderByCreatedAtAsc(Collection<OrderStatus> statuses,
            LocalDateTime before, Pageable page);

    // Reads that return orders to the API fetch the items and the address in the same query: both are lazy, and
    // nothing can load them once the repository call has returned (open-in-view is off).

    @EntityGraph(attributePaths = { "items", "shippingAddress" })
    Optional<Order> findWithDetailsById(Long id);

    // Returns this user's orders, newest first
    @EntityGraph(attributePaths = { "items", "shippingAddress" })
    List<Order> findByBuyerIdOrderByCreatedAtDesc(Long buyerId);

    // every order, for an admin
    @Override
    @EntityGraph(attributePaths = { "items", "shippingAddress" })
    List<Order> findAll(Sort sort);

    // Returns true if this shipping address is used in any order
    boolean existsByShippingAddress_Id(Long shippingAddressId);

    /** Moves every order at {@code from} to {@code to}, a copy of it. */
    @Modifying
    @Query("update Order o set o.shippingAddress = :to where o.shippingAddress = :from")
    void moveOrdersToAddress(@Param("from") ShippingAddress from, @Param("to") ShippingAddress to);

    // Returns this seller's orders, newest first
    @Query("SELECT DISTINCT o FROM Order o JOIN FETCH o.items i "
            + "WHERE i.sellerProfileId = :sellerProfileId ORDER BY o.createdAt DESC")
    List<Order> findBySellerProfileIdOrderByCreatedAtDesc(@Param("sellerProfileId") Long sellerProfileId);
}
