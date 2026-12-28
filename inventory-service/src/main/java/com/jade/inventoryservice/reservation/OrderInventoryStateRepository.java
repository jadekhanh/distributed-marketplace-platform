package com.jade.inventoryservice.reservation;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface OrderInventoryStateRepository extends JpaRepository<OrderInventoryState, Long> {

    @Modifying
    @Query(value = "INSERT INTO order_inventory_state (order_id, reservation_decided, cancelled, created_at)"
            + " VALUES (:orderId, FALSE, FALSE, CURRENT_TIMESTAMP) ON DUPLICATE KEY UPDATE order_id = order_id",
            nativeQuery = true)
    void createIfAbsent(@Param("orderId") Long orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from OrderInventoryState s where s.orderId = :orderId")
    Optional<OrderInventoryState> findForUpdate(@Param("orderId") Long orderId);
}
