package com.jade.catalogservice.product;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

/**
 * Data expected to request to create a new product
 */
public record CreateProductRequest (

    @NotBlank(message = "Product name is required")
    @Size(max = 255, message = "Product name can only have at most 255 characters")
    String name,

    @NotBlank(message = "Product description is required")
    @Size(max = 500, message = "Product description can only have at most 500 characters")
    String description,

    @NotNull(message = "Product price is required")
    @DecimalMin(value = "0.01", message = "Product price must be greater than 0")
    @DecimalMax(value = "99999999.99", message = "Product price is too large")
    BigDecimal price,

    @NotNull(message = "Product quantity is required")
    @Min(value = 0, message = "Product quantity cannot be negative")
    Integer quantity,

    @NotNull(message = "Product category ID is required")
    Long categoryId,

    @NotEmpty(message = "Product image URL is required")
    List<@Size(max = 500, message = "Image URL can only have at most 500 characters") String> url

) {
    
}
