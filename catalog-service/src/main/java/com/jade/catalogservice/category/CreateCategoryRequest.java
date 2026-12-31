package com.jade.catalogservice.category;

import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.NotBlank;

/**
 * Data required inside request  to create category
 * This is a record type because it only carries request data so we only need constructor and getters
 */
public record CreateCategoryRequest(

    // String name must not be blank and must be a string
    @NotBlank(message = "Catergory name is required")
    @Size(max = 255, message = "Category name can only have at most 255 characters")
    String name,

    // String description must not be blank and must be a string
    @NotBlank(message = "Category description is required")
    @Size(max = 500, message = "Category description can only have at most 500 characters")
    String description
) {
}