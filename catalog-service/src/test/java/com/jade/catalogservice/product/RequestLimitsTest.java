package com.jade.catalogservice.product;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import com.jade.catalogservice.category.CreateCategoryRequest;
import com.jade.catalogservice.category.UpdateCategoryRequest;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

/** Each limit is the width of the column the value is stored in. */
class RequestLimitsTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void productFieldsStopAtTheirColumns() {
        BigDecimal most = new BigDecimal("99999999.99");
        assertThat(rejected(new CreateProductRequest(chars(255), chars(500), most, 1, 1L, List.of(chars(500)))))
                .isEmpty();
        assertThat(rejected(new CreateProductRequest(chars(256), chars(501), most.add(BigDecimal.ONE), 1, 1L,
                List.of(chars(501))))).containsExactlyInAnyOrder("name", "description", "price",
                        "url[0].<list element>");
        assertThat(rejected(new UpdateProductRequest(chars(256), chars(501), most.add(BigDecimal.ONE), null, null,
                List.of(chars(501))))).containsExactlyInAnyOrder("name", "description", "price",
                        "urls[0].<list element>");
    }

    @Test
    void categoryFieldsStopAtTheirColumns() {
        assertThat(rejected(new CreateCategoryRequest(chars(255), chars(500)))).isEmpty();
        assertThat(rejected(new CreateCategoryRequest(chars(256), chars(501))))
                .containsExactlyInAnyOrder("name", "description");
        assertThat(rejected(new UpdateCategoryRequest(chars(256), chars(501))))
                .containsExactlyInAnyOrder("name", "description");
    }

    private static Set<String> rejected(Object request) {
        return VALIDATOR.validate(request).stream().map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    private static String chars(int length) {
        return "x".repeat(length);
    }
}
