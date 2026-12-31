package com.jade.reviewservice.review;

import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.jade.marketplace.shared.kafka.events.ReviewCreatedEvent;
import com.jade.reviewservice.client.CatalogServiceClient;
import com.jade.reviewservice.client.SellerServiceClient;
import com.jade.reviewservice.exception.ForbiddenException;
import com.jade.reviewservice.exception.ResourceNotFoundException;
import com.jade.reviewservice.exception.ValidationException;
import com.jade.reviewservice.kafka.ReviewEventProducer;
import com.jade.reviewservice.security.CurrentUserService;

import jakarta.transaction.Transactional;

@Service
public class ReviewService {

    private final ReviewRepository reviewRepository;
    private final CurrentUserService currentUserService;
    private final CatalogServiceClient catalogServiceClient;
    private final SellerServiceClient sellerServiceClient;
    private final ReviewEventProducer reviewEventProducer;

    public ReviewService(ReviewRepository reviewRepository, CurrentUserService currentUserService,
            CatalogServiceClient catalogServiceClient, SellerServiceClient sellerServiceClient,
            ReviewEventProducer reviewEventProducer) {
        this.reviewRepository = reviewRepository;
        this.currentUserService = currentUserService;
        this.catalogServiceClient = catalogServiceClient;
        this.sellerServiceClient = sellerServiceClient;
        this.reviewEventProducer = reviewEventProducer;
    }

    /**
     * Returns a review by id or throws if it does not exist
     */
    public Review findById(Long id) {
        return reviewRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Cannot find review with id: " + id));
    }

    /**
     * Returns all reviews for a product ordered from newest to oldest
     */
    public List<Review> findByProductIdOrderByCreatedAtDesc(Long productId) {
        return reviewRepository.findByProductIdOrderByCreatedAtDesc(productId);
    }

    /**
     * Creates a review for a product and publishes a ReviewCreatedEvent to Kafka
     */
    @Transactional
    public Review createReview(CreateReviewRequest request) {
        Long userId = currentUserService.getCurrentUserId();
        var product = catalogServiceClient.getProduct(request.productId());

        if (reviewRepository.existsByProductIdAndUserId(product.id(), userId)) {
            throw alreadyReviewed(product.id());
        }

        Review review = new Review(userId, product.id(), request.rating(), request.comment());
        Review savedReview;
        try {
            savedReview = reviewRepository.saveAndFlush(review);
        } catch (DataIntegrityViolationException raced) {
            // a second request passed the check above before the first committed; the unique key decides
            throw alreadyReviewed(product.id());
        }

        var sellerProfile = sellerServiceClient.getSellerProfile(product.sellerProfileId());
        reviewEventProducer.publishReviewCreated(new ReviewCreatedEvent(
                savedReview.getId(),
                product.id(),
                userId,
                sellerProfile.userId(),
                product.name(),
                request.rating()));

        return savedReview;
    }

    private static ValidationException alreadyReviewed(Long productId) {
        return new ValidationException("User already leaves review for this product with id: " + productId);
    }

    /**
     * Updates a review owned by the currently logged-in user
     */
    @Transactional
    public Review updateReview(UpdateReviewRequest request) {
        Review review = reviewRepository.findById(request.reviewId())
                .orElseThrow(() -> new ResourceNotFoundException("Cannot find review with id: " + request.reviewId()));

        Long userId = currentUserService.getCurrentUserId();
        if (!userId.equals(review.getUserId())) {
            throw new ForbiddenException(
                    "User does not have permission to modify review with id: " + request.reviewId());
        }

        review.update(request.comment(), request.rating());
        return reviewRepository.save(review);
    }

    /**
     * Deletes a review owned by the currently logged-in user
     */
    @Transactional
    public boolean deleteReview(Long reviewId) {
        Review review = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new ResourceNotFoundException("Cannot find review with id: " + reviewId));

        Long userId = currentUserService.getCurrentUserId();
        if (!userId.equals(review.getUserId())) {
            throw new ForbiddenException("User does not have permission to modify review with id: " + reviewId);
        }

        reviewRepository.delete(review);
        return true;
    }

    /**
     * Hard-deletes a review by id without an ownership check
     * Used for admin content moderation; ADMIN role is enforced on the GraphQL
     * mutation
     */
    @Transactional
    public boolean moderateDeleteReview(Long reviewId) {
        Review review = findById(reviewId);
        reviewRepository.delete(review);
        return true;
    }
}
