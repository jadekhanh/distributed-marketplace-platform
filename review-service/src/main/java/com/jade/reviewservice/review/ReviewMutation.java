package com.jade.reviewservice.review;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import jakarta.validation.Valid;

/**
 * GraphQL for mutating review data
 */
@Controller
public class ReviewMutation {

    private final ReviewService reviewService;

    /**
     * Constructor
     */
    public ReviewMutation(ReviewService reviewService) {
        this.reviewService = reviewService;
    }

    /**
     * Creates a review for a product
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public Review createReview(@Valid @Argument CreateReviewRequest request) {
        return reviewService.createReview(request);
    }

    /**
     * Updates a review owned by the current user
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public Review updateReview(@Valid @Argument UpdateReviewRequest request) {
        return reviewService.updateReview(request);
    }

    /**
     * Deletes a review owned by the current user
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public boolean deleteReview(@Valid @Argument Long reviewId) {
        return reviewService.deleteReview(reviewId);
    }

    /**
     * Deletes a review by an admin
     */
    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public boolean moderateDeleteReview(@Valid @Argument Long reviewId) {
        return reviewService.moderateDeleteReview(reviewId);
    }

}
