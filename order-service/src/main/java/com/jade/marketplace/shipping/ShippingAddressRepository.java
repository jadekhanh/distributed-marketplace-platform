package com.jade.marketplace.shipping;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ShippingAddressRepository extends JpaRepository<ShippingAddress, Long> {

    // Returns this user's saved addresses, newest first
    List<ShippingAddress> findByUserIdAndSavedTrueOrderByCreatedAtDesc(Long userId);

    // Finds one saved address owned by a user
    Optional<ShippingAddress> findByIdAndUserIdAndSavedTrue(Long id, Long userId);

    // The same row, locked until the transaction ends: edits and deletions of one address happen one at a time
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from ShippingAddress a where a.id = :id and a.userId = :userId and a.saved = true")
    Optional<ShippingAddress> findSavedForUpdate(@Param("id") Long id, @Param("userId") Long userId);

    // Returns true if the user already has a default saved address
    boolean existsByUserIdAndSavedTrueAndIsDefaultTrue(Long userId);
}
