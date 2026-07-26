package com.jade.marketplace.shipping;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ShippingAddressRepository extends JpaRepository<ShippingAddress, Long> {

    // Returns this user's saved addresses, newest first
    List<ShippingAddress> findByUserIdAndSavedTrueOrderByCreatedAtDesc(Long userId);

    // Finds one saved address owned by a user
    Optional<ShippingAddress> findByIdAndUserIdAndSavedTrue(Long id, Long userId);

    // Returns true if the user already has a default saved address
    boolean existsByUserIdAndSavedTrueAndIsDefaultTrue(Long userId);
}
