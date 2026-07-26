package com.jade.sellerservice.seller;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface SellerRepository extends JpaRepository<SellerProfile, Long> {

    // Finds a seller profile by user id
    Optional<SellerProfile> findByUserId(Long userId);

    // Returns true if this user already has a seller profile
    boolean existsByUserId(Long userId);

    // Returns true if another seller already uses this store name
    boolean existsByStoreName(String storeName);
}
