package com.jade.catalogservice.category;

import java.util.List;
import java.util.Objects;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.catalogservice.exception.ResourceNotFoundException;
import com.jade.catalogservice.exception.ValidationException;

/**
 * Category service handles all logic for category
 * 
 * Responsibilities:
 * - Find category
 * - Create category
 * - Update category
 */
@Service
public class CategoryService {

    private final CategoryRepository categoryRepository;

    // constructor
    public CategoryService(CategoryRepository categoryRepository) {
        this.categoryRepository = categoryRepository;
    }

    /**
     * Create a new category
     */
    public Category createCategory(CreateCategoryRequest request) {

        // check if category is already created
        if (categoryRepository.existsByName(request.name())) {
            throw new ValidationException("Category already exists: " + request.name());
        }

        // create new category using information from request
        Category category = new Category(request.name(), request.description());

        // save and return new category into MySQL database using CategoryRepository
        return Objects.requireNonNull(categoryRepository.save(category));
    }

    /**
     * Get all categories in the database
     */
    public List<Category> findAllCategories() {
        return categoryRepository.findAll();
    }

    /**
     * Find a category by its id
     */
    public @NonNull Category findById(@NonNull Long id) {
        return Objects.requireNonNull(categoryRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Category not found with id: " + id)));
    }

    /**
     * Updates category fields
     * 
     * @return
     */
    public Category updateCategory(@NonNull Long id, UpdateCategoryRequest request) {
        // get category by its id
        Category category = findById(id);

        // if request name is not null, update category name
        if (request.name() != null && !request.name().isBlank()) {
            category.setName(request.name());
        }

        // if request description is not null, update category description
        if (request.description() != null && !request.description().isBlank()) {
            category.setDescription(request.description());
        }

        // save and return updated category into MySQL database using CategoryRepository
        return Objects.requireNonNull(categoryRepository.save(category));
    }

    /**
     * Delete a category by its id
     */
    public boolean deleteCategory(@NonNull Long id) {
        // get category by its id
        Category category = findById(id);

        // delete category from MySQL database using CategoryRepository
        categoryRepository.delete(Objects.requireNonNull(category));

        return true;
    }
}
