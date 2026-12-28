package com.jade.catalogservice.product;

import java.util.List;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.BatchMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.stereotype.Controller;

/**
 * GraphQL queries for reading product data
 */
@Controller
public class ProductQuery {

    private final ProductService productService;
    private final StockReader stockReader;

    /**
     * Constructor
     */
    public ProductQuery(ProductService productService, StockReader stockReader) {
        this.productService = productService;
        this.stockReader = stockReader;
    }

    /**
     * Return all products
     */
    @QueryMapping
    public List<Product> products() {
        return productService.findAllProducts();
    }
    
    /**
     * Return product by its ID
     */
    @QueryMapping
    public Product product(@Argument Long id) {
        return productService.findById(id);
    }

    /**
     * Return products under a specified category
     */
    @QueryMapping
    public List<Product> productsByCategory(@Argument Long categoryId) {
        return productService.findAllProductsByCategory(categoryId);
    }

    /**
     * Return products owned by a seller
     */
    @QueryMapping
    public List<Product> productsBySeller(@Argument Long sellerId) {
        return productService.findAllProductsBySeller(sellerId);
    }

    /**
     * Searches products by name keyword
     */
    @QueryMapping
    public List<Product> searchProducts(@Argument String keyword) {
        return productService.searchProducts(keyword);
    }

    /**
     * Resolves Product.quantity for queries and mutations from inventory-service, one call per request
     */
    @BatchMapping(typeName = "Product", field = "quantity")
    public List<Integer> quantity(List<Product> products) {
        return stockReader.sellableQuantities(products);
    }
}
