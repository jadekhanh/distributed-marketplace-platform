package com.jade.catalogservice.category;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import jakarta.validation.Valid;

/**
 * GraphQl mutations for changing category data
 */
@Controller
public class CategoryMutation {

    private final CategoryService categoryService;

    /**
     * Constructor of the controller
     * 
     * @param categoryService
     */
    public CategoryMutation(CategoryService categoryService) {
        this.categoryService = categoryService;
    }

    /**
     * Creates a new category
     */
    @MutationMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'SELLER')")
    public Category createCategory(@Argument @Valid CreateCategoryRequest request) {
        return categoryService.createCategory(request);
    }

    /**
     * Updates an existing category
     */
    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public Category updateCategory(@Argument Long id, @Argument @Valid UpdateCategoryRequest request) {
        return categoryService.updateCategory(id, request);
    }

    /**
     * Deletes an existing category
     */
    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public boolean deleteCategory(@Argument Long id) {
        return categoryService.deleteCategory(id);
    }
}