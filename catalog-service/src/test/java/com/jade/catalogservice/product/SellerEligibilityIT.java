package com.jade.catalogservice.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryRepository;
import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import com.jade.internalauth.InternalServiceTokens;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Whether a product may be seen or bought follows its seller's current state, through the real GraphQL and
 * internal REST entry points, with a REAL Redis 7 container (loopback port, 128 MB cap, no host mounts).
 * seller-service and inventory-service are loopback HTTP stubs. Synthetic identities and keys only.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:seller_eligibility;DB_CLOSE_DELAY=-1;MODE=MySQL",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false",
        "remote-http.response-timeout=1s"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SellerEligibilityIT {

    enum Seller {
        ACTIVE, INACTIVE, MISSING, SERVER_ERROR, REFUSED, SLOW
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<Long, Seller> SELLERS = new ConcurrentHashMap<>();
    private static final ExecutorService STUB_THREADS = Executors.newCachedThreadPool();
    private static final HttpServer STUB = startStub();
    private static final GenericContainer<?> REDIS = startRedis();

    private static final long GOOD_SELLER = 1;
    private static final long OTHER_SELLER = 2;
    /** What seller-service says about the signed-in caller (/internal/sellers/me). */
    private static volatile Seller me = Seller.ACTIVE;
    /** How inventory-service answers a request to record stock; ACTIVE accepts it. */
    private static volatile Seller inventory = Seller.ACTIVE;

    @Autowired MockMvc mvc;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired StringRedisTemplate redis;

    private Long categoryId;
    private Long goodProduct;
    private Long otherProduct;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String stub = "http://127.0.0.1:" + STUB.getAddress().getPort();
        registry.add("services.seller-service.url", () -> stub);
        registry.add("services.inventory-service.url", () -> stub);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
        STUB_THREADS.shutdownNow();
    }

    @BeforeEach
    void twoActiveSellersWithOneProductEach() {
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
        products.deleteAll();
        categories.deleteAll();
        SELLERS.clear();
        me = Seller.ACTIVE;
        inventory = Seller.ACTIVE;
        SELLERS.put(GOOD_SELLER, Seller.ACTIVE);
        SELLERS.put(OTHER_SELLER, Seller.ACTIVE);
        Category category = categories.save(new Category("Plushies", "Soft things"));
        categoryId = category.getId();
        goodProduct = products.save(new Product(GOOD_SELLER, "Bear plush", "d", category, BigDecimal.TEN, 5)).getId();
        otherProduct = products.save(new Product(OTHER_SELLER, "Fox plush", "d", category, BigDecimal.ONE, 5)).getId();
    }

    // ---- listing and search ----

    @ParameterizedTest
    @EnumSource(value = Seller.class, names = { "MISSING", "INACTIVE" })
    void anIneligibleSellerHidesOnlyTheirOwnProducts(Seller state) throws Exception {
        SELLERS.put(OTHER_SELLER, state);

        assertThat(ids(graphql("{ products { id } }"), "products")).containsExactly(goodProduct);
        assertThat(ids(graphql("{ searchProducts(keyword: \"plush\") { id } }"), "searchProducts"))
                .containsExactly(goodProduct);
        assertThat(ids(graphql("{ productsByCategory(categoryId: " + categoryId + ") { id } }"),
                "productsByCategory")).containsExactly(goodProduct);
        assertThat(ids(graphql("{ productsBySeller(sellerId: " + OTHER_SELLER + ") { id } }"), "productsBySeller"))
                .isEmpty();
    }

    // ---- direct lookup, cache miss ----

    @ParameterizedTest
    @EnumSource(value = Seller.class, names = { "MISSING", "INACTIVE" })
    void anIneligibleSellersProductIsNotFoundOnACacheMiss(Seller state) throws Exception {
        SELLERS.put(OTHER_SELLER, state);

        assertNotFound(lookup(otherProduct), otherProduct);
        assertThat(internalStatus(otherProduct)).isEqualTo(404);
        assertThat(redis.hasKey(key(otherProduct))).isFalse();
    }

    // ---- direct lookup, cache hit ----

    @ParameterizedTest
    @EnumSource(value = Seller.class, names = { "MISSING", "INACTIVE" })
    void aCachedProductDoesNotOutliveItsSellersEligibility(Seller state) throws Exception {
        assertVisible(otherProduct);
        assertThat(redis.hasKey(key(otherProduct))).isTrue();

        SELLERS.put(OTHER_SELLER, state);

        assertThat(redis.hasKey(key(otherProduct))).as("the stale entry is still there").isTrue();
        assertNotFound(lookup(otherProduct), otherProduct);
        // cart-service (add, update, checkout) and review-service read products here
        assertThat(internalStatus(otherProduct)).isEqualTo(404);
        assertVisible(goodProduct);
    }

    @Test
    void anEligibleSellersCachedProductIsStillServed() throws Exception {
        assertVisible(goodProduct);
        assertVisible(goodProduct);
        assertThat(internalStatus(goodProduct)).isEqualTo(200);
    }

    /** seller-service has no reactivation today; catalog must still not remember a verdict. */
    @Test
    void aSellerReportedActiveAgainIsVisibleAgain() throws Exception {
        assertVisible(otherProduct);
        SELLERS.put(OTHER_SELLER, Seller.INACTIVE);
        assertNotFound(lookup(otherProduct), otherProduct);

        SELLERS.put(OTHER_SELLER, Seller.ACTIVE);

        assertVisible(otherProduct);
    }

    // ---- seller-service failures are not deletions ----

    @ParameterizedTest
    @EnumSource(value = Seller.class, names = { "SERVER_ERROR", "REFUSED", "SLOW" })
    void aFailingSellerServiceIsReportedNotTreatedAsDeletion(Seller state) throws Exception {
        SELLERS.put(OTHER_SELLER, state);

        for (String query : List.of("{ products { id } }", "{ product(id: " + otherProduct + ") { id } }")) {
            JsonNode body = graphql(query);
            assertThat(body.path("errors").path(0).path("message").asText()).as(query)
                    .contains("required service");
            assertThat(body.path("data").isNull() || body.path("data").isMissingNode()).as(query).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Seller.class, names = { "SERVER_ERROR", "REFUSED", "SLOW" })
    void aCachedProductIsNotServedWhenEligibilityCannotBeChecked(Seller state) throws Exception {
        assertVisible(otherProduct);

        SELLERS.put(OTHER_SELLER, state);

        assertThat(lookup(otherProduct).path("errors").path(0).path("message").asText()).contains("required service");
        assertThat(internalStatus(otherProduct)).isEqualTo(500);
        SELLERS.put(OTHER_SELLER, Seller.ACTIVE);
        assertVisible(otherProduct); // nothing was thrown away because of the outage
    }

    @Test
    void aProductThatDoesNotExistIsNotFoundForOtherServices() {
        assertThat(internalStatus(999_999L)).isEqualTo(404);
    }

    // ---- a suspended seller keeps the SELLER role, so selling must be refused by profile state ----

    @Test
    void aSuspendedSellerCannotListAProductOrCreateACategory() throws Exception {
        me = Seller.INACTIVE;

        assertError(graphql(createProduct(), seller()), "Seller profile is deactivated");
        assertError(graphql(createCategory("Sneaky"), seller()), "Seller profile is deactivated");
        assertThat(products.count()).isEqualTo(2);
        assertThat(categories.existsByName("Sneaky")).isFalse();
    }

    /** As before this change: an active seller, a SELLER who has no profile yet, and an admin. */
    @Test
    void othersCanStillCreateCategories() throws Exception {
        assertThat(graphql(createCategory("One"), seller()).has("errors")).isFalse();
        me = Seller.MISSING;
        assertThat(graphql(createCategory("Two"), seller()).has("errors")).isFalse();
        me = Seller.SERVER_ERROR;
        assertThat(graphql(createCategory("Three"), token("ADMIN")).has("errors")).isFalse();
    }

    @Test
    void aSellerWhoseStateCannotBeReadCannotCreateACategory() throws Exception {
        me = Seller.SERVER_ERROR;

        assertThat(graphql(createCategory("Unknown"), seller()).path("errors").path(0).path("message").asText())
                .contains("required service");
        assertThat(categories.existsByName("Unknown")).isFalse();
    }

    // ---- a product exists only with its stock ----

    @ParameterizedTest
    @EnumSource(value = Seller.class, names = { "SERVER_ERROR", "REFUSED", "SLOW" })
    void aProductWhoseStockCannotBeRecordedIsNotCreatedAndTheNameStaysFree(Seller failure) throws Exception {
        inventory = failure;

        assertThat(graphql(createProduct(), seller()).has("errors")).isTrue();
        assertThat(products.count()).isEqualTo(2);

        inventory = Seller.ACTIVE;
        JsonNode retried = graphql(createProduct(), seller());
        assertThat(retried.has("errors")).as(retried.toString()).isFalse();
        assertThat(products.count()).isEqualTo(3);
    }

    // ---- helpers ----

    private static String createCategory(String name) {
        return "mutation { createCategory(request: {name: \"" + name + "\", description: \"d\"}) { id } }";
    }

    private String createProduct() {
        return "mutation { createProduct(request: {name: \"New\", description: \"d\", price: 1.0, quantity: 1, "
                + "categoryId: " + categoryId + ", url: [\"https://example.test/a.png\"]}) { id } }";
    }

    private static String seller() {
        return token("SELLER");
    }

    private static String token(String role) {
        return "Bearer " + Jwts.builder().subject("u@example.test").claim("userId", 7)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor("test-only-synthetic-jwt-signing-key-not-for-deployment"
                        .getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static void assertError(JsonNode body, String message) {
        assertThat(body.path("errors").path(0).path("message").asText()).as(body.toString()).isEqualTo(message);
    }

    private JsonNode graphql(String query) throws Exception {
        return graphql(query, null);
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

    private JsonNode lookup(Long id) throws Exception {
        return graphql("{ product(id: " + id + ") { id } }");
    }

    private void assertVisible(Long id) throws Exception {
        JsonNode body = lookup(id);
        assertThat(body.path("data").path("product").path("id").asLong()).as(body.toString()).isEqualTo(id);
    }

    private static void assertNotFound(JsonNode body, Long id) {
        assertThat(body.path("errors").path(0).path("message").asText()).as(body.toString())
                .isEqualTo("Product not found with id: " + id);
    }

    private static List<Long> ids(JsonNode body, String field) {
        assertThat(body.has("errors")).as(body.toString()).isFalse();
        List<Long> ids = new ArrayList<>();
        body.path("data").path(field).forEach(node -> ids.add(node.path("id").asLong()));
        return ids;
    }

    private int internalStatus(Long id) {
        InternalAuthProperties caller = new InternalAuthProperties();
        caller.setServiceName("cart-service");
        caller.setSigningKey("test-only-synthetic-internal-key-cart-service-0123456789abcdef");
        String token = new InternalServiceTokens(caller, "test-only-synthetic-jwt-signing-key-not-for-deployment")
                .issue("catalog-service");
        try {
            return mvc.perform(get("/internal/products/" + id)
                    .header(InternalServiceAuthenticationFilter.HEADER, "Bearer " + token)).andReturn().getResponse().getStatus();
        } catch (Exception unhandled) {
            return 500; // MockMvc rethrows what a server would answer with a 500
        }
    }

    private static String key(Long productId) {
        return "product:v2:" + productId;
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(STUB_THREADS); // a slow answer must not block the others
            server.createContext("/internal/sellers/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                boolean mine = path.endsWith("/me");
                long id = mine ? GOOD_SELLER : Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
                Seller state = mine ? me : SELLERS.getOrDefault(id, Seller.MISSING);
                if (state == Seller.SLOW) {
                    try {
                        Thread.sleep(2_500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                int status = switch (state) {
                    case MISSING -> 404;
                    case SERVER_ERROR -> 500;
                    case REFUSED -> 401;
                    default -> 200;
                };
                byte[] body = status != 200 ? new byte[0]
                        : ("{\"id\":" + id + ",\"userId\":" + id + ",\"storeName\":\"s\",\"active\":"
                                + (state != Seller.INACTIVE) + "}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.createContext("/internal/inventory/availability", exchange -> {
                byte[] body = "{\"quantities\":{}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.createContext("/internal/inventory", exchange -> {
                Seller state = inventory;
                if (state == Seller.SLOW) {
                    try {
                        Thread.sleep(2_500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                exchange.sendResponseHeaders(state == Seller.SERVER_ERROR ? 500 : state == Seller.REFUSED ? 401 : 201,
                        -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Stopped by Testcontainers when the JVM exits: the cached application context outlives this class. */
    private static GenericContainer<?> startRedis() {
        GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7"))
                .withExposedPorts(6379)
                .withReuse(false)
                .withCommand("redis-server", "--save", "", "--appendonly", "no")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(128L * 1024 * 1024)
                        .withMemorySwap(128L * 1024 * 1024)
                        .withPortBindings(new com.github.dockerjava.api.model.PortBinding(
                                com.github.dockerjava.api.model.Ports.Binding.bindIp("127.0.0.1"),
                                new com.github.dockerjava.api.model.ExposedPort(6379))));
        redis.start();
        return redis;
    }
}
