package com.jade.cartservice.cart;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import com.jade.internalauth.InternalServiceTokens;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * What a buyer and order-service are told when catalog-service no longer offers a product in a cart. Full
 * application on H2; catalog-service and inventory-service are a loopback stub, the Redis cache is a double.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:unavailable_product;DB_CLOSE_DELAY=-1;MODE=MySQL",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnavailableProductTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final ObjectMapper JSON = new ObjectMapper();
    static final long USER = 101;
    static final String GONE = "Product is no longer available: 7";

    static volatile int catalogStatus;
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
            server.createContext("/", exchange -> {
                exchange.sendResponseHeaders(catalogStatus, -1);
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
    void oneItemInTheCart() {
        catalogStatus = 404;
        jdbc.update("DELETE FROM cart_items");
        jdbc.update("DELETE FROM carts");
        jdbc.update("INSERT INTO carts (user_id, updated_at) VALUES (?, CURRENT_TIMESTAMP)", USER);
        jdbc.update("INSERT INTO cart_items (cart_id, product_id, quantity, revision) SELECT id, 7, 1, 0 FROM carts");
    }

    @Test
    void addAndUpdateNameTheUnavailableProduct() throws Exception {
        assertThat(message("mutation { addToCart(request: {productId: 7, quantity: 1}) { userId } }")).isEqualTo(GONE);
        assertThat(message("mutation { updateCart(request: {productId: 7, quantity: 2}) { userId } }"))
                .isEqualTo(GONE);
        assertThat(message("{ getCartTotal }")).isEqualTo(GONE);
    }

    @Test
    void theItemCanStillBeRemoved() throws Exception {
        JsonNode body = graphql("mutation { removeFromCart(id: 7) { userId } }");
        assertThat(body.has("errors")).as(body.toString()).isFalse();
    }

    @Test
    void checkoutIsAnsweredWithAConflict() throws Exception {
        assertThat(checkoutRead()).isEqualTo(409);
    }

    @Test
    void anOutageIsNotReportedAsAnUnavailableProduct() throws Exception {
        catalogStatus = 500;

        assertThat(message("mutation { addToCart(request: {productId: 7, quantity: 1}) { userId } }"))
                .isEqualTo("A required service is temporarily unavailable. Please try again.");
        assertThat(checkoutRead()).isEqualTo(500);
    }

    private String message(String query) throws Exception {
        JsonNode body = graphql(query);
        return body.at("/errors/0/message").asText();
    }

    private static String userToken() {
        return "Bearer " + Jwts.builder().subject("u@example.test").claim("userId", USER)
                .claim("roles", List.of("ROLE_BUYER")).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private JsonNode graphql(String query) throws Exception {
        var result = mvc.perform(MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", userToken())
                .content(JSON.writeValueAsString(Map.of("query", query)))).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(MockMvcRequestBuilders.asyncDispatch(result)).andReturn();
        }
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** The read order-service makes at checkout. */
    private int checkoutRead() {
        InternalAuthProperties caller = new InternalAuthProperties();
        caller.setServiceName("order-service");
        caller.setSigningKey("test-only-synthetic-internal-key-order-service-0123456789abcdef");
        try {
            return mvc.perform(MockMvcRequestBuilders.get("/internal/carts/me")
                    .header("Authorization", userToken())
                    .header(InternalServiceAuthenticationFilter.HEADER,
                            "Bearer " + new InternalServiceTokens(caller, JWT).issue("cart-service")))
                    .andReturn().getResponse().getStatus();
        } catch (Exception unhandled) {
            return 500; // MockMvc rethrows what a server would answer with a 500
        }
    }
}
