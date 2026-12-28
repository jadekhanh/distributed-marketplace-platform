package com.jade.catalogservice.product;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.graphql.GraphQlAutoConfiguration;
import org.springframework.boot.autoconfigure.graphql.servlet.GraphQlWebMvcAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.exception.ForbiddenException;
import com.jade.catalogservice.exception.GlobalExceptionHandler;
import com.jade.catalogservice.security.JwtFilter;
import com.jade.catalogservice.security.JwtService;
import com.jade.catalogservice.security.SecurityConfig;
import com.jade.internalauth.InternalAuthAutoConfiguration;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * GraphQL over HTTP through the real Spring Security filter chain, method security, the real
 * schema, real resolvers and the real GraphQL error mapping. ProductService is a test double.
 * Inspects HTTP status, "data" and "errors" for each caller. Synthetic identities only.
 */
@WebMvcTest(controllers = { ProductMutation.class, ProductQuery.class })
@ImportAutoConfiguration({ GraphQlAutoConfiguration.class, GraphQlWebMvcAutoConfiguration.class })
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, InternalAuthAutoConfiguration.class,
        GlobalExceptionHandler.class, StockReader.class })
@TestPropertySource(properties = {
        "jwt.secret=" + ProductGraphQlHttpSecurityTest.JWT,
        "jwt.expiration-ms=3600000",
        "internal-auth.signing-key=test-only-synthetic-internal-key-catalog-service-0123456789abcdef",
        "internal-auth.callers.cart-service=test-only-synthetic-internal-key-cart-service-0123456789abcdef",
        "internal-auth.callers.review-service=test-only-synthetic-internal-key-review-service-0123456789abcdef",
        "internal-auth.callers.seller-service=test-only-synthetic-internal-key-seller-service-0123456789abcdef"
})
class ProductGraphQlHttpSecurityTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final ObjectMapper JSON = new ObjectMapper();

    static final String UPDATE = "mutation { updateProduct(id: 10, request: {categoryId: 2, name: \"New\"}) "
            + "{ id name category { id } } }";

    @Autowired MockMvc mvc;
    @MockitoBean ProductService productService;
    @MockitoBean com.jade.catalogservice.client.InventoryServiceClient inventoryServiceClient;

    static String token(String role) {
        return "Bearer " + Jwts.builder().subject(role.toLowerCase() + "@example.test").claim("userId", 7)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }

    record Result(int status, JsonNode body) {
        boolean hasErrors() {
            return body.hasNonNull("errors") && body.get("errors").size() > 0;
        }
        String firstError() {
            return body.get("errors").get(0).get("message").asText();
        }
        boolean dataIsNull() {
            return !body.hasNonNull("data");
        }
    }

    Result post(String query, String authorization) throws Exception {
        var rb = MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(java.util.Map.of("query", query)));
        if (authorization != null) {
            rb.header("Authorization", authorization);
        }
        MockHttpServletResponse r = mvc.perform(rb).andReturn().getResponse();
        return new Result(r.getStatus(), JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)));
    }

    @Test
    void anonymousCannotUpdateProducts() throws Exception {
        Result r = post(UPDATE, null);
        assertEquals(200, r.status()); // GraphQL reports authorization failures in the body
        assertTrue(r.hasErrors());
        assertEquals("Access Denied", r.firstError());
        assertTrue(r.dataIsNull());
        verifyNoInteractions(productService);
    }

    @Test
    void invalidTokenIsTreatedAsAnonymous() throws Exception {
        Result r = post(UPDATE, "Bearer not.a.jwt");
        assertEquals(200, r.status());
        assertEquals("Access Denied", r.firstError());
        verifyNoInteractions(productService);
    }

    @Test
    void buyerAndAdminAreNotSellers() throws Exception {
        for (String role : List.of("BUYER", "ADMIN")) {
            Result r = post(UPDATE, token(role));
            assertTrue(r.hasErrors(), role);
            assertEquals("Access Denied", r.firstError(), role);
            assertTrue(r.dataIsNull(), role);
        }
        verifyNoInteractions(productService);
    }

    @Test
    void sellerUpdateBindsCategoryIdToTheServiceRequest() throws Exception {
        Category category = new Category("Toys", "synthetic");
        org.springframework.test.util.ReflectionTestUtils.setField(category, "id", 2L);
        Product product = new Product(5L, "New", "d", category, BigDecimal.ONE, 1);
        product.setId(10L);
        when(productService.updateProduct(eq(10L), any())).thenReturn(product);

        Result r = post(UPDATE, token("SELLER"));

        assertEquals(200, r.status());
        assertFalse(r.hasErrors(), () -> r.body().toString());
        assertEquals("2", r.body().at("/data/updateProduct/category/id").asText());
        ArgumentCaptor<UpdateProductRequest> captor = ArgumentCaptor.forClass(UpdateProductRequest.class);
        verify(productService).updateProduct(eq(10L), captor.capture());
        assertEquals(2L, captor.getValue().categoryId()); // the GraphQL input field reaches the service
        assertEquals("New", captor.getValue().name());
    }

    @Test
    void anotherSellersRejectionSurfacesAsAnErrorWithoutData() throws Exception {
        when(productService.updateProduct(eq(10L), any()))
                .thenThrow(new ForbiddenException("You do not have permission to modify this product"));
        Result r = post(UPDATE, token("SELLER"));
        assertEquals("You do not have permission to modify this product", r.firstError());
        assertTrue(r.dataIsNull());
    }

    @Test
    void unexpectedFailuresDoNotLeakInternalDetails() throws Exception {
        when(productService.updateProduct(eq(10L), any())).thenThrow(new IllegalStateException(
                "could not connect to jdbc:mysql://internal-db.example.test:3306 as app_user"));
        Result r = post(UPDATE, token("SELLER"));
        assertTrue(r.hasErrors());
        assertFalse(r.body().toString().contains("jdbc"), r.body().toString());
        assertFalse(r.body().toString().contains("internal-db"), r.body().toString());
    }

    @Test
    void publicCatalogReadsRemainAnonymous() throws Exception {
        Category category = new Category("Toys", "synthetic");
        org.springframework.test.util.ReflectionTestUtils.setField(category, "id", 2L);
        Product product = new Product(5L, "Public", "d", category, BigDecimal.ONE, 1);
        product.setId(10L);
        when(productService.findAllProducts()).thenReturn(List.of(product));
        Result r = post("{ products { id name } }", null);
        assertEquals(200, r.status());
        assertFalse(r.hasErrors(), () -> r.body().toString());
        assertEquals("Public", r.body().at("/data/products/0/name").asText());
    }
}
