package com.jade.marketplace.shipping;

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
    void checkoutAddressFieldsStopAtTheirColumns() {
        assertThat(rejected(new PlaceOrderRequest(chars(255), chars(500), chars(255), chars(100), chars(20),
                chars(100), chars(50), false))).isEmpty();
        assertThat(rejected(new PlaceOrderRequest(chars(256), chars(501), chars(256), chars(101), chars(21),
                chars(101), chars(51), false))).containsExactlyInAnyOrder("recipientName", "street", "city", "state",
                        "postalCode", "country", "phone");
    }

    private static Set<String> rejected(Object request) {
        return VALIDATOR.validate(request).stream().map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    private static String chars(int length) {
        return "x".repeat(length);
    }
}
