package com.jade.paymentservice.payment;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface OrderPaymentStateRepository extends JpaRepository<OrderPaymentState, Long> {

    @Modifying
    @Query(value = "INSERT INTO order_payment_state (order_id, cancelled, created_at)"
            + " VALUES (:orderId, FALSE, CURRENT_TIMESTAMP) ON DUPLICATE KEY UPDATE order_id = order_id",
            nativeQuery = true)
    void createIfAbsent(@Param("orderId") Long orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from OrderPaymentState s where s.orderId = :orderId")
    Optional<OrderPaymentState> findForUpdate(@Param("orderId") Long orderId);
}
