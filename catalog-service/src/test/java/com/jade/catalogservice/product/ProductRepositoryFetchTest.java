package com.jade.catalogservice.product;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.hibernate.Hibernate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryRepository;

/**
 * open-in-view is false, so GraphQL resolves Product.category and Product.images AFTER the service
 * call (and its transaction) has returned. The list queries must therefore load both eagerly.
 * In-memory H2, no Flyway (the real MySQL schema is validated by the executable-JAR validation).
 */
@DataJpaTest(properties = { "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop" })
@Transactional(propagation = Propagation.NOT_SUPPORTED) // each repository call is its own transaction, results are detached
class ProductRepositoryFetchTest {

    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;

    private Product saveProduct(Long sellerId, String name) {
        Category c = categories.save(new Category("cat-" + UUID.randomUUID(), "synthetic"));
        Product p = new Product(sellerId, name, "synthetic description", c, new BigDecimal("9.99"), 3);
        p.addImage(new ProductImage(p, "https://example.test/" + UUID.randomUUID() + ".png"));
        return products.save(p);
    }

    private static void assertDetailsLoaded(List<Product> list) {
        assertFalse(list.isEmpty());
        for (Product p : list) {
            assertTrue(Hibernate.isInitialized(p.getCategory()), "category must be loaded for GraphQL");
            assertTrue(Hibernate.isInitialized(p.getImages()), "images must be loaded for GraphQL");
        }
    }

    @Test
    void findAllLoadsCategoryAndImages() {
        saveProduct(1L, "all-" + UUID.randomUUID());
        assertDetailsLoaded(products.findAll());
    }

    @Test
    void findByCategoryIdLoadsCategoryAndImages() {
        Product p = saveProduct(1L, "bycat-" + UUID.randomUUID());
        assertDetailsLoaded(products.findByCategoryId(p.getCategory().getId()));
    }

    @Test
    void findBySellerIdLoadsCategoryAndImages() {
        long seller = 4242L + (System.nanoTime() % 1000);
        saveProduct(seller, "byseller-" + UUID.randomUUID());
        assertDetailsLoaded(products.findBySellerId(seller));
    }

    @Test
    void searchLoadsCategoryAndImages() {
        String key = "needle" + UUID.randomUUID().toString().substring(0, 8);
        saveProduct(1L, key + "-x");
        assertDetailsLoaded(products.findByNameContainingIgnoreCase(key.toUpperCase()));
    }
}
