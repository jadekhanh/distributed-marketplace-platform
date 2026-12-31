package com.jade.reviewservice.review;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

/** Each limit is the width of the column the value is stored in. */
class RequestLimitsTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void ratingIsOneToFiveAndTheCommentFitsItsColumn() {
        assertThat(rejected(new CreateReviewRequest(1L, 1, chars(2000)))).isEmpty();
        assertThat(rejected(new CreateReviewRequest(1L, 5, null))).isEmpty();
        assertThat(rejected(new CreateReviewRequest(1L, 0, chars(2001))))
                .containsExactlyInAnyOrder("rating", "comment");
        assertThat(rejected(new UpdateReviewRequest(1L, 6, chars(2001))))
                .containsExactlyInAnyOrder("rating", "comment");
    }

    private static Set<String> rejected(Object request) {
        return VALIDATOR.validate(request).stream().map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    private static String chars(int length) {
        return "x".repeat(length);
    }
}
