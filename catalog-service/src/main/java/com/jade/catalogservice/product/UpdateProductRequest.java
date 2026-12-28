package com.jade.catalogservice.product;

import java.math.BigDecimal;
import java.util.List;


import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;

/**
 * Data required to request to update product
 * All fields are optional
 */
public record UpdateProductRequest (

    String name,

    String description,

    @DecimalMin(value = "0.01", message = "Product price must be greater than 0")
    BigDecimal price,

    @Min(value = 0, message = "Product quantity cannot be negative")
    Integer quantity,

    // id of the new category (matches the GraphQL input field categoryId); null keeps the current one
    Long categoryId,

    List<String> urls

) {
    
}
