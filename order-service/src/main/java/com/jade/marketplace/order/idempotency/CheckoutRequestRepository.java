package com.jade.marketplace.order.idempotency;

import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface CheckoutRequestRepository extends JpaRepository<CheckoutRequest, CheckoutRequest.Key> {

    // A second request with the same key waits here until the first commits or rolls back.
    @Modifying
    @Query(value = "INSERT INTO checkout_requests (buyer_id, idempotency_key, request_fingerprint, created_at)"
            + " VALUES (:buyerId, :key, :fingerprint, :now) ON DUPLICATE KEY UPDATE buyer_id = buyer_id",
            nativeQuery = true)
    void claim(@Param("buyerId") Long buyerId, @Param("key") String key,
            @Param("fingerprint") String fingerprint, @Param("now") LocalDateTime now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CheckoutRequest r where r.buyerId = :buyerId and r.idempotencyKey = :key")
    Optional<CheckoutRequest> findForUpdate(@Param("buyerId") Long buyerId, @Param("key") String key);
}
