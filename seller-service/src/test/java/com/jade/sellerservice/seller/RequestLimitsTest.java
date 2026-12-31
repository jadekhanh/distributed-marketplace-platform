package com.jade.sellerservice.seller;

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
    void storeFieldsStopAtTheirLimits() {
        assertThat(rejected(new CreateSellerProfileRequest(chars(100), chars(500)))).isEmpty();
        assertThat(rejected(new CreateSellerProfileRequest(chars(101), chars(501))))
                .containsExactlyInAnyOrder("storeName", "description");
        assertThat(rejected(new UpdateSellerProfileRequest(null, chars(501)))).containsExactly("description");
    }

    private static Set<String> rejected(Object request) {
        return VALIDATOR.validate(request).stream().map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    private static String chars(int length) {
        return "x".repeat(length);
    }
}
