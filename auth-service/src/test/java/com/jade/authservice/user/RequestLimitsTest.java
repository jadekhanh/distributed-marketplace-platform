package com.jade.authservice.user;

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
    void registrationFieldsStopAtTheirColumnsAndAtBcryptsLimit() {
        String email = "a@" + "b".repeat(60) + ".test";
        assertThat(rejected(new RegisterRequest(email, chars(72), chars(255), chars(255), null))).isEmpty();
        assertThat(rejected(new RegisterRequest(email, chars(73), chars(256), chars(256), null)))
                .containsExactlyInAnyOrder("password", "firstName", "lastName");
    }

    private static Set<String> rejected(Object request) {
        return VALIDATOR.validate(request).stream().map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    private static String chars(int length) {
        return "x".repeat(length);
    }
}
