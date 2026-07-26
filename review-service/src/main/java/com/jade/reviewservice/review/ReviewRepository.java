package com.jade.reviewservice.review;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ReviewRepository extends JpaRepository<Review, Long> {

    // Returns this product's reviews, newest first
    List<Review> findByProductIdOrderByCreatedAtDesc(Long productId);

    // Returns true if this user has reviewed this product
    boolean existsByProductIdAndUserId(Long productId, Long userId);

    // Returns this user's reviews, newest first
    List<Review> findByUserIdOrderByCreatedAtDesc(Long userId);
}
