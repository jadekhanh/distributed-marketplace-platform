package com.jade.marketplace.order;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface OrderFulfillmentRepository extends JpaRepository<OrderFulfillment, Long> {

    List<OrderFulfillment> findByOrderId(Long orderId);

    List<OrderFulfillment> findBySellerProfileId(Long sellerProfileId);

    boolean existsByOrderIdAndStatusNot(Long orderId, FulfillmentStatus status);
}
