package com.jade.sellerservice.seller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import com.jade.internalauth.InternalServiceTokens;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Closing and deactivating a storefront, through the real GraphQL and internal REST entry points and a real
 * repository. auth-service is a loopback HTTP stub. Synthetic identities and keys only.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:seller_lifecycle;DB_CLOSE_DELAY=-1;MODE=MySQL")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SellerLifecycleTest {

    private static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> AUTH_CALLS = new CopyOnWriteArrayList<>();
    private static final HttpServer AUTH = startAuthStub();
    private static volatile int authStatus = 200;

    private static final long SELLER_USER = 7;
    private static final long OTHER_USER = 8;

    @Autowired MockMvc mvc;
    @Autowired SellerRepository sellers;
    @Autowired PlatformTransactionManager transactionManager;

    private Long sellerId;
    private Long otherId;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("services.auth-service.url", () -> "http://127.0.0.1:" + AUTH.getAddress().getPort());
    }

    @AfterAll
    static void stopStub() {
        AUTH.stop(0);
    }

    @BeforeEach
    void twoSellers() {
        sellers.deleteAll();
        AUTH_CALLS.clear();
        authStatus = 200;
        sellerId = sellers.save(new SellerProfile(SELLER_USER, "Bear shop", "d")).getId();
        otherId = sellers.save(new SellerProfile(OTHER_USER, "Fox shop", "d")).getId();
    }

    // ---- what other services are told ----

    @Test
    void aMissingSellerIsNotFoundNotAServerError() throws Exception {
        assertThat(internal("catalog-service", "/internal/sellers/999999", null)).isEqualTo(404);
        assertThat(internal("review-service", "/internal/sellers/999999", null)).isEqualTo(404);
        assertThat(internal("order-service", "/internal/sellers/me", token(999, "SELLER"))).isEqualTo(404);
    }

    @Test
    void anExistingSellerIsStillReturned() throws Exception {
        assertThat(internal("catalog-service", "/internal/sellers/" + sellerId, null)).isEqualTo(200);
    }

    // ---- closure: deleteMySellerProfile closes, it no longer deletes ----

    @Test
    void closingKeepsTheProfileItsIdAndItsStoreName() throws Exception {
        JsonNode closed = graphql("mutation { deleteMySellerProfile }", token(SELLER_USER, "SELLER"));

        assertThat(closed.path("data").path("deleteMySellerProfile").asBoolean()).as(closed.toString()).isTrue();
        assertSuspended(sellerId, "Bear shop");
        assertThat(sellers.findById(otherId)).get().extracting(SellerProfile::isActive).isEqualTo(true);
        // order-service still finds the owner, so outstanding orders can be shipped
        assertThat(internal("order-service", "/internal/sellers/me", token(SELLER_USER, "SELLER"))).isEqualTo(200);
    }

    @Test
    void closingAndDeactivatingNeverAskAuthServiceToRemoveTheRole() throws Exception {
        graphql("mutation { deleteMySellerProfile }", token(SELLER_USER, "SELLER"));
        deactivate(otherId);

        assertSuspended(sellerId, "Bear shop");
        assertSuspended(otherId, "Fox shop");
        assertThat(AUTH_CALLS).isEmpty();
    }

    @Test
    void closingAndDeactivatingWorkWhileAuthServiceIsFailing() throws Exception {
        authStatus = 500;

        JsonNode closed = graphql("mutation { deleteMySellerProfile }", token(SELLER_USER, "SELLER"));
        deactivate(otherId);

        assertThat(closed.has("errors")).as(closed.toString()).isFalse();
        assertSuspended(sellerId, "Bear shop");
        assertSuspended(otherId, "Fox shop");
    }

    @Test
    void repeatedRequestsAreRefusedAndChangeNothing() throws Exception {
        String seller = token(SELLER_USER, "SELLER");
        graphql("mutation { deleteMySellerProfile }", seller);

        assertError(graphql("mutation { deleteMySellerProfile }", seller), "Seller profile is deactivated");
        assertError(graphql("mutation { deactivateSeller(id: " + sellerId + ") { id } }", token(1, "ADMIN")),
                "Seller profile is already inactive");
        deactivate(otherId);
        assertError(graphql("mutation { deactivateSeller(id: " + otherId + ") { id } }", token(1, "ADMIN")),
                "Seller profile is already inactive");
        assertError(graphql("mutation { deleteMySellerProfile }", token(OTHER_USER, "SELLER")),
                "Seller profile is deactivated");
        assertSuspended(sellerId, "Bear shop");
        assertSuspended(otherId, "Fox shop");
    }

    /** With a token from before the closure, and with one issued after it. */
    @Test
    void aSuspendedSellerCannotRegisterAgainOrEditTheStore() throws Exception {
        String before = token(SELLER_USER, "SELLER");
        graphql("mutation { deleteMySellerProfile }", before);

        for (String authorization : new String[] { before, token(SELLER_USER, "SELLER"), token(SELLER_USER, "BUYER") }) {
            assertError(graphql(create("New shop"), authorization), "This user already has a seller profile");
        }
        assertError(graphql("mutation { updateMySellerProfile(request: {storeName: \"Renamed\"}) { id } }", before),
                "Seller profile is deactivated");
        assertError(graphql(create("Bear shop"), token(99, "BUYER")), "Store name is already taken");
        assertSuspended(sellerId, "Bear shop");
    }

    /** An edit that was already in flight must not write the old active flag back. */
    @Test
    void aConcurrentEditCannotReopenASuspendedStore() {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        TransactionTemplate inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        outer.executeWithoutResult(tx -> {
            SellerProfile editing = sellers.findById(sellerId).orElseThrow();
            inner.executeWithoutResult(other -> sellers.findById(sellerId).orElseThrow().deactivate());
            editing.setDescription("edited meanwhile");
        });

        assertThat(sellers.findById(sellerId)).get().extracting(SellerProfile::isActive).isEqualTo(false);
    }

    // ---- deactivation ----

    @Test
    void deactivationLeavesOtherSellersAlone() throws Exception {
        deactivate(sellerId);

        assertSuspended(sellerId, "Bear shop");
        assertThat(sellers.findById(otherId)).get().extracting(SellerProfile::isActive).isEqualTo(true);
        assertThat(internal("catalog-service", "/internal/sellers/" + sellerId, null)).isEqualTo(200);
    }

    // ---- authorization ----

    @Test
    void onlyTheRightCallersCanRemoveAStorefront() throws Exception {
        for (String authorization : new String[] { null, token(SELLER_USER, "BUYER") }) {
            assertDenied(graphql("mutation { deleteMySellerProfile }", authorization));
        }
        for (String authorization : new String[] { null, token(SELLER_USER, "BUYER"), token(OTHER_USER, "SELLER") }) {
            assertDenied(graphql("mutation { deactivateSeller(id: " + sellerId + ") { id } }", authorization));
        }
        assertThat(sellers.findById(sellerId)).get().extracting(SellerProfile::isActive).isEqualTo(true);
        assertThat(AUTH_CALLS).isEmpty();
    }

    // ---- helpers ----

    private void assertSuspended(Long id, String storeName) {
        assertThat(sellers.findById(id)).get()
                .extracting(SellerProfile::getId, SellerProfile::getStoreName, SellerProfile::isActive)
                .containsExactly(id, storeName, false);
    }

    private static void assertError(JsonNode body, String message) {
        assertThat(body.path("errors").path(0).path("message").asText()).as(body.toString()).isEqualTo(message);
    }

    private void deactivate(Long id) throws Exception {
        JsonNode body = graphql("mutation { deactivateSeller(id: " + id + ") { id } }", token(1, "ADMIN"));
        assertThat(body.has("errors")).as(body.toString()).isFalse();
    }

    private static String create(String storeName) {
        return "mutation { createSellerProfile(request: {storeName: \"" + storeName
                + "\", description: \"d\"}) { id } }";
    }

    private static void assertDenied(JsonNode body) {
        assertThat(body.path("errors").path(0).path("message").asText()).as(body.toString())
                .isEqualTo("Access Denied");
    }

    private JsonNode graphql(String query, String authorization) throws Exception {
        var request = post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("query", query)));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        MvcResult result = mvc.perform(request).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(asyncDispatch(result)).andReturn();
        }
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int internal(String caller, String path, String authorization) {
        InternalAuthProperties properties = new InternalAuthProperties();
        properties.setServiceName(caller);
        properties.setSigningKey("test-only-synthetic-internal-key-" + caller + "-0123456789abcdef");
        var request = get(path).header(InternalServiceAuthenticationFilter.HEADER,
                "Bearer " + new InternalServiceTokens(properties, JWT).issue("seller-service"));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        try {
            return mvc.perform(request).andReturn().getResponse().getStatus();
        } catch (Exception unhandled) {
            return 500; // MockMvc rethrows what a server would answer with a 500
        }
    }

    private static String token(long userId, String role) {
        return "Bearer " + Jwts.builder().subject("user" + userId + "@example.test").claim("userId", userId)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static HttpServer startAuthStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                AUTH_CALLS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
                exchange.sendResponseHeaders(authStatus, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
