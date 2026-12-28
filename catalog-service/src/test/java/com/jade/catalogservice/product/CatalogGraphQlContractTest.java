package com.jade.catalogservice.product;

import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.GraphQlTest;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryQuery;
import com.jade.catalogservice.category.CategoryService;

/** Real schema + real resolvers, services as test doubles, synthetic data only. */
@GraphQlTest({ ProductQuery.class, CategoryQuery.class })
class CatalogGraphQlContractTest {

    @Autowired GraphQlTester graphQl;
    @MockitoBean ProductService productService;
    @MockitoBean CategoryService categoryService;

    @Test
    void productExposesSellerIdCategoryAndImages() {
        Category category = new Category("Plushies", "synthetic");
        ReflectionTestUtils.setField(category, "id", 2L);
        Product product = new Product(3L, "Synthetic Plush", "synthetic description", category, new BigDecimal("9.99"), 5);
        product.setId(10L);
        ProductImage image = new ProductImage(product, "https://example.test/a.png");
        ReflectionTestUtils.setField(image, "id", 7L);
        product.addImage(image);
        when(productService.findAllProductsBySeller(3L)).thenReturn(List.of(product));

        graphQl.document("""
                { productsBySeller(sellerId: 3) {
                    id sellerId name description price quantity createdAt
                    category { id name }
                    images { id url product { id } }
                } }""")
                .execute().errors().verify()
                .path("productsBySeller[0].id").entity(String.class).isEqualTo("10")
                .path("productsBySeller[0].sellerId").entity(String.class).isEqualTo("3")
                .path("productsBySeller[0].price").entity(Double.class).isEqualTo(9.99)
                .path("productsBySeller[0].quantity").entity(Integer.class).isEqualTo(5)
                .path("productsBySeller[0].category.name").entity(String.class).isEqualTo("Plushies")
                .path("productsBySeller[0].images[0].url").entity(String.class).isEqualTo("https://example.test/a.png")
                .path("productsBySeller[0].images[0].product.id").entity(String.class).isEqualTo("10");
    }
}
