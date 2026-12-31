package com.jade.catalogservice.category;

import jakarta.validation.constraints.Size;
/**
 * Data required inside request to update category
 * 
 * This is a record type instead of class since it only carries request data so we only need to have a constructor and setters
 */
public record UpdateCategoryRequest(

    // this field can be optional
    @Size(max = 255, message = "Category name can only have at most 255 characters")
    String name,

    // this field can be optional
    @Size(max = 500, message = "Category description can only have at most 500 characters")
    String description
) {
}