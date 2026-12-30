package com.jade.cartservice.cart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.cartservice.redis.CartCacheService;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * updateCart over HTTP through the real application: filter chain, GraphQL coercion, argument binding, bean
 * validation, method security, service, JPA (H2) and the real internal HTTP clients. Catalog and inventory are a
 * loopback stub that answers as those services do (500 for an unknown product or insufficient stock, since neither
 * maps its exceptions for REST). Only the Redis cache is a double. Synthetic identities only.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:update_cart_graphql;DB_CLOSE_DELAY=-1;MODE=MySQL",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UpdateCartGraphQlTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final ObjectMapper JSON = new ObjectMapper();
    static final long ALICE = 101;
    static final long BOB = 202;
    static final long UNKNOWN_PRODUCT = 999;
    static final int STOCK = 10;

    static final String UPDATE = "mutation($r: UpdateCartItemRequest!) { updateCart(request: $r) "
            + "{ userId items { productId quantity } } }";

    static final List<String> remoteCalls = new CopyOnWriteArrayList<>();
    static final HttpServer stub = startStub();

    @DynamicPropertySource
    static void remoteServices(DynamicPropertyRegistry registry) {
        String url = "http://127.0.0.1:" + stub.getAddress().getPort();
        registry.add("services.catalog-service.url", () -> url);
        registry.add("services.inventory-service.url", () -> url);
    }

    static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/internal/products/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                remoteCalls.add(path);
                long id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
                byte[] body = ("{\"id\":" + id + ",\"name\":\"synthetic\",\"price\":1.00,\"quantity\":" + STOCK
                        + ",\"sellerProfileId\":1}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                if (id == UNKNOWN_PRODUCT || id <= 0) {
                    exchange.sendResponseHeaders(500, -1);
                } else {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
                exchange.close();
            });
            server.createContext("/internal/inventory/validate", exchange -> {
                remoteCalls.add(exchange.getRequestURI().getPath());
                int quantity = JSON.readTree(exchange.getRequestBody()).get("quantity").asInt();
                exchange.sendResponseHeaders(quantity > STOCK ? 500 : 204, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean CartCacheService cartCacheService;

    @BeforeEach
    void carts() {
        jdbc.update("DELETE FROM cart_items");
        jdbc.update("DELETE FROM carts");
        givenItem(ALICE, 7, 3);
        givenItem(BOB, 7, 4);
        givenItem(BOB, 8, 5);
        remoteCalls.clear();
        clearInvocations(cartCacheService);
    }

    // ---- accepted updates ----

    @ParameterizedTest
    @ValueSource(ints = { 1, 5, STOCK })
    void updatesTheQuantity(int quantity) throws Exception {
        JsonNode body = update(ALICE, input(7L, quantity));

        assertThat(body.has("errors")).as(body.toString()).isFalse();
        assertThat(body.at("/data/updateCart/userId").asLong()).isEqualTo(ALICE);
        assertThat(body.at("/data/updateCart/items")).hasSize(1);
        assertThat(body.at("/data/updateCart/items/0/productId").asLong()).isEqualTo(7);
        assertThat(body.at("/data/updateCart/items/0/quantity").asInt()).isEqualTo(quantity);
        assertThat(rows(ALICE)).extracting(row -> row.get("quantity")).containsExactly(quantity);
        verify(cartCacheService).removeCart(ALICE);
    }

    @Test
    void changesOnlyTheCallersOwnCart() throws Exception {
        List<Map<String, Object>> bobBefore = rows(BOB);

        assertThat(update(ALICE, input(7L, 2)).has("errors")).isFalse();

        assertThat(rows(BOB)).isEqualTo(bobBefore);
    }

    // ---- GraphQL schema rejects the request before any application code ----

    @Test
    void schemaRejectsNullAndMissingFields() throws Exception {
        assertSchemaError(input(7L, null), "quantity");
        assertSchemaError(input(null, 2), "productId");
        assertSchemaError(Map.of("productId", 7), "quantity");
        assertSchemaError(Map.of("quantity", 2), "productId");
        // a type error names the variable and the expected type, not the field
        assertSchemaError(Map.of("productId", 7, "quantity", "two"), "Int");
    }

    // ---- bean validation ----

    @ParameterizedTest
    @ValueSource(ints = { 0, -1, Integer.MIN_VALUE })
    void beanValidationRejectsQuantitiesBelowOne(int quantity) throws Exception {
        assertRejected(ALICE, input(7L, quantity), "updateCart.request.quantity: Quantity must be at least 1");
        assertThat(remoteCalls).isEmpty();
    }

    // ---- authorization ----

    @Test
    void anonymousIsDenied() throws Exception {
        List<Map<String, Object>> before = everything();

        JsonNode body = post(UPDATE, Map.of("r", input(7L, 2)), null);

        assertError(body, "Access Denied");
        assertThat(everything()).isEqualTo(before);
        assertThat(remoteCalls).isEmpty();
        verifyNoInteractions(cartCacheService);
    }

    // ---- business rules ----

    @Test
    void productOnlyInAnotherUsersCartIsNotFound() throws Exception {
        assertRejected(ALICE, input(8L, 2), "Product not found in cart with id: 8");
    }

    @Test
    void userWithoutACartGetsNotFoundAndNoCartIsCreated() throws Exception {
        assertRejected(303, input(7L, 2), "Product not found in cart with id: 7");
    }

    // inventory and catalog answer 500 for these, so the caller cannot be told the real reason (existing contract)
    @ParameterizedTest
    @ValueSource(longs = { UNKNOWN_PRODUCT, 0, -5 })
    void invalidProductIdChangesNothing(long productId) throws Exception {
        assertRejected(ALICE, input(productId, 2), "A required service is temporarily unavailable. Please try again.");
    }

    @Test
    void nonNumericProductIdChangesNothing() throws Exception {
        List<Map<String, Object>> before = everything();

        JsonNode body = update(ALICE, Map.of("productId", "abc", "quantity", 2));

        assertThat(body.get("errors")).isNotEmpty();
        assertThat(body.at("/data/updateCart").isMissingNode() || body.at("/data/updateCart").isNull()).isTrue();
        assertThat(everything()).isEqualTo(before);
        assertThat(remoteCalls).isEmpty();
    }

    @Test
    void insufficientStockChangesNothing() throws Exception {
        assertRejected(ALICE, input(7L, STOCK + 1), "A required service is temporarily unavailable. Please try again.");
        assertThat(remoteCalls).contains("/internal/inventory/validate");
    }

    // ---- helpers ----

    void givenItem(long userId, long productId, int quantity) {
        jdbc.update("INSERT INTO carts (user_id, updated_at) SELECT ?, CURRENT_TIMESTAMP"
                + " WHERE NOT EXISTS (SELECT 1 FROM carts WHERE user_id = ?)", userId, userId);
        jdbc.update("INSERT INTO cart_items (cart_id, product_id, quantity, revision)"
                + " SELECT id, ?, ?, 0 FROM carts WHERE user_id = ?", productId, quantity, userId);
    }

    List<Map<String, Object>> rows(long userId) {
        return everything().stream().filter(row -> ((Number) row.get("user_id")).longValue() == userId).toList();
    }

    List<Map<String, Object>> everything() {
        return jdbc.queryForList("SELECT c.user_id, c.updated_at, i.product_id, i.quantity, i.revision"
                + " FROM carts c LEFT JOIN cart_items i ON i.cart_id = c.id ORDER BY c.user_id, i.product_id");
    }

    static Map<String, Object> input(Long productId, Integer quantity) {
        Map<String, Object> input = new HashMap<>();
        input.put("productId", productId);
        input.put("quantity", quantity);
        return input;
    }

    JsonNode update(long userId, Map<String, ?> input) throws Exception {
        String token = Jwts.builder().subject("user" + userId + "@example.test").claim("userId", userId)
                .claim("roles", List.of("ROLE_BUYER")).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
        return post(UPDATE, Map.of("r", input), "Bearer " + token);
    }

    JsonNode post(String query, Map<String, ?> variables, String authorization) throws Exception {
        var request = MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("query", query, "variables", variables)));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        var result = mvc.perform(request).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(MockMvcRequestBuilders.asyncDispatch(result)).andReturn();
        }
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    static void assertError(JsonNode body, String message) {
        assertThat(body.at("/errors")).as(body.toString()).hasSize(1);
        assertThat(body.at("/errors/0/message").asText()).isEqualTo(message);
        assertThat(body.at("/errors/0/path/0").asText()).isEqualTo("updateCart");
        assertThat(body.at("/data/updateCart").isMissingNode() || body.at("/data/updateCart").isNull()).isTrue();
    }

    void assertRejected(long userId, Map<String, ?> input, String message) throws Exception {
        List<Map<String, Object>> before = everything();
        assertError(update(userId, input), message);
        assertThat(everything()).isEqualTo(before);
        verifyNoInteractions(cartCacheService);
    }

    void assertSchemaError(Map<String, ?> input, String field) throws Exception {
        List<Map<String, Object>> before = everything();
        JsonNode body = update(ALICE, input);
        assertThat(body.has("data")).as(body.toString()).isFalse();
        assertThat(body.at("/errors/0/extensions/classification").asText()).isEqualTo("ValidationError");
        assertThat(body.at("/errors/0/message").asText()).contains(field);
        assertThat(everything()).isEqualTo(before);
        assertThat(remoteCalls).isEmpty();
    }
}
