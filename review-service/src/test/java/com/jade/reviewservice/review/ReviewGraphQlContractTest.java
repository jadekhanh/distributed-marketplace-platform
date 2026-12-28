package com.jade.reviewservice.review;

import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.GraphQlTest;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

/** Real schema + real resolvers, ReviewService as a test double, synthetic data only. */
@GraphQlTest(ReviewQuery.class)
class ReviewGraphQlContractTest {

    @Autowired GraphQlTester graphQl;
    @MockitoBean ReviewService reviewService;

    private static Review review(long id, long userId, long productId, int rating, String comment) {
        Review r = new Review(userId, productId, rating, comment);
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    @Test
    void reviewExposesProductIdAndUserIdAndAllowsMissingComment() {
        when(reviewService.findById(5L)).thenReturn(review(5, 42, 9, 4, null));
        graphQl.document("{ review(id: 5) { id productId userId rating comment createdAt } }")
                .execute().errors().verify()
                .path("review.id").entity(String.class).isEqualTo("5")
                .path("review.productId").entity(String.class).isEqualTo("9")
                .path("review.userId").entity(String.class).isEqualTo("42")
                .path("review.rating").entity(Integer.class).isEqualTo(4)
                .path("review.comment").valueIsNull();
    }

    @Test
    void reviewsByProductResolvesList() {
        when(reviewService.findByProductIdOrderByCreatedAtDesc(9L))
                .thenReturn(List.of(review(1, 1, 9, 5, "great"), review(2, 2, 9, 3, "ok")));
        graphQl.document("{ reviewsByProduct(productId: 9) { id productId comment } }")
                .execute().errors().verify()
                .path("reviewsByProduct[0].comment").entity(String.class).isEqualTo("great")
                .path("reviewsByProduct[1].productId").entity(String.class).isEqualTo("9");
    }
}
