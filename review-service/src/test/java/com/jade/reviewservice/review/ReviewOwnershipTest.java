package com.jade.reviewservice.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jade.reviewservice.client.CatalogServiceClient;
import com.jade.reviewservice.client.SellerServiceClient;
import com.jade.reviewservice.exception.ForbiddenException;
import com.jade.reviewservice.kafka.ReviewEventProducer;
import com.jade.reviewservice.security.CurrentUserService;

/** Users may change only their own reviews. User 1 wrote review 200; user 2 is a stranger. */
class ReviewOwnershipTest {

    ReviewRepository repository = mock(ReviewRepository.class);
    CurrentUserService currentUser = mock(CurrentUserService.class);
    ReviewService service = new ReviewService(repository, currentUser, mock(CatalogServiceClient.class),
            mock(SellerServiceClient.class), mock(ReviewEventProducer.class));
    Review review = new Review(1L, 30L, 5, "original");

    @BeforeEach
    void setUp() {
        when(repository.findById(200L)).thenReturn(Optional.of(review));
        when(repository.save(any(Review.class))).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    void strangerCannotUpdateAReview() {
        when(currentUser.getCurrentUserId()).thenReturn(2L);
        assertThrows(ForbiddenException.class,
                () -> service.updateReview(new UpdateReviewRequest(200L, 1, "vandalised")));
        assertEquals("original", review.getComment());
        assertEquals(5, review.getRating());
        verify(repository, never()).save(any());
    }

    @Test
    void strangerCannotDeleteAReview() {
        when(currentUser.getCurrentUserId()).thenReturn(2L);
        assertThrows(ForbiddenException.class, () -> service.deleteReview(200L));
        verify(repository, never()).delete(any());
    }

    @Test
    void authorCanUpdateAndDelete() {
        when(currentUser.getCurrentUserId()).thenReturn(1L);
        assertEquals("edited", service.updateReview(new UpdateReviewRequest(200L, 4, "edited")).getComment());
        service.deleteReview(200L);
        verify(repository).delete(review);
    }
}
