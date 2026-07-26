package com.jade.marketplace.order;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<Order, Long> {

    // Returns this user's orders, newest first
    List<Order> findByBuyerIdOrderByCreatedAtDesc(Long buyerId);

    // Returns true if this shipping address is used in any order
    boolean existsByShippingAddress_Id(Long shippingAddressId);

    // Returns this seller's orders, newest first
    @Query("SELECT DISTINCT o FROM Order o JOIN FETCH o.items i "
            + "WHERE i.sellerProfileId = :sellerProfileId ORDER BY o.createdAt DESC")
    List<Order> findBySellerProfileIdOrderByCreatedAtDesc(@Param("sellerProfileId") Long sellerProfileId);
}
