package com.jade.catalogservice.product;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;


import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;

/**
 * Data required to request to update product
 * All fields are optional
 */
public record UpdateProductRequest (

    @Size(max = 255, message = "Product name can only have at most 255 characters")
    String name,

    @Size(max = 500, message = "Product description can only have at most 500 characters")
    String description,

    @DecimalMin(value = "0.01", message = "Product price must be greater than 0")
    @DecimalMax(value = "99999999.99", message = "Product price is too large")
    BigDecimal price,

    @Min(value = 0, message = "Product quantity cannot be negative")
    Integer quantity,

    // id of the new category (matches the GraphQL input field categoryId); null keeps the current one
    Long categoryId,

    List<@Size(max = 500, message = "Image URL can only have at most 500 characters") String> urls

) {
    
}
