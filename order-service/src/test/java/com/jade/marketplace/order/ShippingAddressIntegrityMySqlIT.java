package com.jade.marketplace.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * An order keeps the address it was placed with, whatever later happens to the buyer's address book. Real HTTP against
 * the running application and real MySQL 8.4; cart, inventory and seller are loopback stubs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ShippingAddressIntegrityMySqlIT {

    private static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long BUYER = 101;
    private static final long OTHER = 202;
    private static final long SELLER_USER = 1005;
    private static final int RACES = 20;
    private static final String FIELDS = "id recipientName street city state postalCode country phone saved isDefault";

    private static final ExecutorService STUB_THREADS = Executors.newFixedThreadPool(8);
    private static final HttpServer STUB = startStub();
    private static final MySQLContainer<?> MYSQL = startMySql();

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
        registry.add("spring.flyway.locations",
                () -> "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath());
        registry.add("jwt.secret", () -> JWT);
        registry.add("internal-auth.signing-key",
                () -> "test-only-synthetic-internal-key-order-service-0123456789abcdef");
        registry.add("internal-auth.callers.seller-service",
                () -> "test-only-synthetic-internal-key-seller-service-0123456789abcdef");
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:1");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("spring.kafka.admin.auto-create", () -> "false");
        String stub = "http://127.0.0.1:" + STUB.getAddress().getPort();
        for (String service : List.of("cart", "inventory", "seller")) {
            registry.add("services." + service + "-service.url", () -> stub);
        }
        for (String service : List.of("notification", "payment", "auth")) {
            registry.add("services." + service + "-service.url", () -> "http://localhost:1");
        }
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
        STUB_THREADS.shutdownNow();
    }

    @BeforeEach
    void emptyTables() {
        for (String table : List.of("order_fulfillments", "order_items", "outbox_events", "checkout_requests",
                "orders", "shipping_addresses")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    // ---- the defect ----

    @Test
    void editingASavedAddressDoesNotChangeTheOrderPlacedWithIt() throws Exception {
        long order = place("1 Old Street", true);
        long saved = onlySaved();

        ok(update(saved, BUYER, "street: \"2 New Street\""));

        assertThat(streetOf(order)).isEqualTo("1 Old Street");
        assertThat(savedStreets(BUYER)).containsExactly("2 New Street");
        assertThat(onlySaved()).isEqualTo(saved); // the address book entry keeps its identity
    }

    // ---- checkout ----

    @Test
    void anAddressThatIsNotSavedStaysOffTheAddressBook() throws Exception {
        long order = place("1 Once Street", false);

        assertThat(savedStreets(BUYER)).isEmpty();
        assertThat(streetOf(order)).isEqualTo("1 Once Street");
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void checkingOutAgainWithASavedAddressDoesNotSaveItTwice() throws Exception {
        long first = place("1 Old Street", true);
        long saved = onlySaved();
        long second = place("1 Old Street", true);
        assertThat(onlySaved()).isEqualTo(saved);

        ok(update(saved, BUYER, "street: \"2 New Street\""));
        long third = place("2 New Street", true);

        assertThat(streetOf(first)).isEqualTo("1 Old Street");
        assertThat(streetOf(second)).isEqualTo("1 Old Street");
        assertThat(streetOf(third)).isEqualTo("2 New Street");
        assertThat(onlySaved()).isEqualTo(saved);
    }

    @Test
    void aDifferenceInAnyFieldIsADifferentSavedAddress() throws Exception {
        place("1 Old Street", true);
        place("1 old street", true);

        assertThat(savedStreets(BUYER)).containsExactlyInAnyOrder("1 Old Street", "1 old street");
    }

    // ---- orders written before the fix, which share the address book's own row ----

    @Test
    void editingAnAddressThatOldOrdersShareLeavesThemAsTheyWere() throws Exception {
        long saved = legacyAddress("1 Old Street");
        long first = legacyOrder(saved, "CONFIRMED");
        long second = legacyOrder(saved, "DELIVERED");

        ok(update(saved, BUYER, "street: \"2 New Street\", city: \"Dayton\""));
        ok(update(saved, BUYER, "street: \"3 Newer Street\""));

        assertThat(streetOf(first)).isEqualTo("1 Old Street");
        assertThat(streetOf(second)).isEqualTo("1 Old Street");
        assertThat(savedStreets(BUYER)).containsExactly("3 Newer Street");
        assertThat(onlySaved()).isEqualTo(saved);
        assertThat(rows()).isEqualTo(2); // the address book entry and one copy for both orders
    }

    @Test
    void aSellerShipsAnOldOrderToTheAddressItWasPlacedWith() throws Exception {
        long saved = legacyAddress("1 Old Street");
        long order = legacyOrder(saved, "CONFIRMED");
        ok(update(saved, BUYER, "street: \"2 New Street\""));

        JsonNode shipped = ok(query("mutation { markOrderShipped(id: " + order
                + ") { status shippingAddress { street } } }", SELLER_USER, "SELLER"));

        assertThat(shipped.at("/markOrderShipped/shippingAddress/street").asText()).isEqualTo("1 Old Street");
        assertThat(streetOf(order)).isEqualTo("1 Old Street");
    }

    // ---- deletion ----

    @Test
    void aSavedAddressCanBeDeletedAndItsOrdersKeepIt() throws Exception {
        long order = place("1 Old Street", true);
        long saved = onlySaved();

        ok(delete(saved, BUYER));

        assertThat(savedStreets(BUYER)).isEmpty();
        assertThat(streetOf(order)).isEqualTo("1 Old Street");
    }

    @Test
    void deletingAnAddressThatOldOrdersShareLeavesThemAsTheyWereAndMovesTheDefault() throws Exception {
        place("9 Other Street", true); // the default
        long other = onlySaved();
        jdbc.update("UPDATE shipping_addresses SET is_default = FALSE WHERE id = ?", other);
        long saved = legacyAddress("1 Old Street");
        long order = legacyOrder(saved, "SHIPPED");

        ok(delete(saved, BUYER));

        assertThat(savedStreets(BUYER)).containsExactly("9 Other Street");
        assertThat(streetOf(order)).isEqualTo("1 Old Street");
        assertThat(jdbc.queryForObject("SELECT is_default FROM shipping_addresses WHERE id = ?", Boolean.class,
                other)).isTrue();
    }

    // ---- someone else ----

    @Test
    void anotherUserCanNeitherReadNorChangeAnAddress() throws Exception {
        long saved = legacyAddress("1 Old Street");
        long order = legacyOrder(saved, "CONFIRMED");
        String refusal = "Saved shipping address cannot be found: " + saved;

        assertRefused(update(saved, OTHER, "street: \"Stolen\""), refusal);
        assertRefused(delete(saved, OTHER), refusal);
        assertRefused(query("mutation { setDefaultShippingAddress(id: " + saved + ") { id } }", OTHER, "BUYER"),
                refusal);
        assertThat(savedStreets(OTHER)).isEmpty();
        assertRefused(query("{ findById(id: " + order + ") { shippingAddress { street } } }", OTHER, "BUYER"),
                "You do not have permission to view order with id: " + order);

        assertThat(savedStreets(BUYER)).containsExactly("1 Old Street");
        assertThat(rows()).isEqualTo(1);
    }

    // ---- concurrency ----

    @Test
    void checkoutAndAnEditAtOnceEachKeepTheirOwnValues() throws Exception {
        for (int i = 0; i < RACES; i++) {
            emptyTables();
            long earlier = place("1 Old Street", true);
            long saved = onlySaved();
            long[] placed = new long[1];

            together(() -> {
                placed[0] = place("1 Old Street", true);
                return null;
            }, () -> ok(update(saved, BUYER, "street: \"2 New Street\"")));

            assertThat(streetOf(earlier)).isEqualTo("1 Old Street");
            assertThat(streetOf(placed[0])).isEqualTo("1 Old Street");
            assertThat(savedStreets(BUYER)).contains("2 New Street");
        }
    }

    @Test
    void editsAtOnceOfASharedAddressLoseNeitherChangeNorHistory() throws Exception {
        for (int i = 0; i < RACES; i++) {
            emptyTables();
            long saved = legacyAddress("1 Old Street");
            long order = legacyOrder(saved, "CONFIRMED");

            together(() -> ok(update(saved, BUYER, "street: \"2 New Street\"")),
                    () -> ok(update(saved, BUYER, "city: \"Dayton\"")));

            assertThat(jdbc.queryForObject("SELECT CONCAT(street, ', ', city) FROM shipping_addresses WHERE id = ?",
                    String.class, saved)).isEqualTo("2 New Street, Dayton");
            assertThat(addressOf(order)).isEqualTo("1 Old Street, Columbus");
            assertThat(rows()).isEqualTo(2);
        }
    }

    @Test
    void anEditAndADefaultChangeAtOnceDoNotUndoEachOther() throws Exception {
        for (int i = 0; i < RACES; i++) {
            emptyTables();
            long saved = legacyAddress("1 Old Street");
            jdbc.update("UPDATE shipping_addresses SET is_default = FALSE WHERE id = ?", saved);

            together(() -> ok(update(saved, BUYER, "street: \"2 New Street\"")),
                    () -> ok(query("mutation { setDefaultShippingAddress(id: " + saved + ") { id } }", BUYER,
                            "BUYER")));

            assertThat(jdbc.queryForObject("SELECT CONCAT(street, ' ', is_default) FROM shipping_addresses"
                    + " WHERE id = ?", String.class, saved)).isEqualTo("2 New Street 1");
        }
    }

    @Test
    void anEditAndADeletionAtOnceNeverDamageTheOrder() throws Exception {
        for (int i = 0; i < RACES; i++) {
            emptyTables();
            long saved = legacyAddress("1 Old Street");
            long order = legacyOrder(saved, "CONFIRMED");

            together(() -> update(saved, BUYER, "street: \"2 New Street\""), () -> ok(delete(saved, BUYER)));

            assertThat(savedStreets(BUYER)).isEmpty();
            assertThat(streetOf(order)).isEqualTo("1 Old Street");
        }
    }

    /** Shipping rewrites the order row while the edit moves the order to the copy. */
    @Test
    void anEditAndAShipmentAtOnceLeaveTheOrderOnItsCopy() throws Exception {
        for (int i = 0; i < RACES; i++) {
            emptyTables();
            long saved = legacyAddress("1 Old Street");
            long order = legacyOrder(saved, "CONFIRMED");

            together(() -> ok(update(saved, BUYER, "street: \"2 New Street\"")),
                    () -> ok(query("mutation { markOrderShipped(id: " + order + ") { id } }", SELLER_USER, "SELLER")));

            assertThat(streetOf(order)).isEqualTo("1 Old Street");
        }
    }

    // ---- helpers ----

    private long place(String street, boolean save) throws Exception {
        return ok(query("mutation { placeOrder(idempotencyKey: \"" + UUID.randomUUID() + "\", request: "
                + "{recipientName: \"R\", street: \"" + street + "\", city: \"Columbus\", state: \"OH\", "
                + "postalCode: \"43000\", country: \"US\", phone: \"5550100\", saveAddress: " + save + "}) { id } }",
                BUYER, "BUYER")).at("/placeOrder/id").asLong();
    }

    /** A saved address row as an earlier release wrote it: the one its orders point at. */
    private long legacyAddress(String street) {
        jdbc.update("INSERT INTO shipping_addresses (user_id, recipient_name, street, city, state, postal_code,"
                + " country, phone, saved, is_default, created_at) VALUES (?, 'R', ?, 'Columbus', 'OH', '43000', 'US',"
                + " '5550100', TRUE, TRUE, '2026-01-01')", BUYER, street);
        return jdbc.queryForObject("SELECT MAX(id) FROM shipping_addresses", Long.class);
    }

    private long legacyOrder(long address, String status) {
        jdbc.update("INSERT INTO orders (buyer_id, shipping_address_id, status, total_amount, created_at)"
                + " VALUES (?, ?, ?, 10.00, NOW())", BUYER, address, status);
        long order = jdbc.queryForObject("SELECT MAX(id) FROM orders", Long.class);
        jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, seller_profile_id, quantity,"
                + " unit_price) VALUES (?, 1, 'p', 5, 1, 10.00)", order);
        return order;
    }

    private long onlySaved() {
        return jdbc.queryForObject("SELECT id FROM shipping_addresses WHERE saved", Long.class);
    }

    private int rows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shipping_addresses", Integer.class);
    }

    private String addressOf(long order) {
        return jdbc.queryForObject("SELECT CONCAT(a.street, ', ', a.city) FROM orders o JOIN shipping_addresses a"
                + " ON a.id = o.shipping_address_id WHERE o.id = ?", String.class, order);
    }

    /** As the buyer reads it through the API. */
    private String streetOf(long order) throws Exception {
        return ok(query("{ findById(id: " + order + ") { shippingAddress { street } } }", BUYER, "BUYER"))
                .at("/findById/shippingAddress/street").asText();
    }

    private List<String> savedStreets(long user) throws Exception {
        return ok(query("{ savedShippingAddresses { " + FIELDS + " } }", user, "BUYER"))
                .path("savedShippingAddresses").findValuesAsText("street");
    }

    private JsonNode update(long address, long user, String changes) throws Exception {
        return query("mutation { updateShippingAddress(id: " + address + ", request: {" + changes + "}) { " + FIELDS
                + " } }", user, "BUYER");
    }

    private JsonNode delete(long address, long user) throws Exception {
        return query("mutation { deleteShippingAddress(id: " + address + ") }", user, "BUYER");
    }

    private interface Call {
        Object get() throws Exception;
    }

    private static void together(Call first, Call second) {
        CyclicBarrier start = new CyclicBarrier(2);
        List<CompletableFuture<Void>> both = List.of(first, second).stream()
                .map(call -> CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        call.get();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })).toList();
        both.forEach(CompletableFuture::join);
    }

    private JsonNode query(String query, long user, String role) throws Exception {
        String token = Jwts.builder().subject("u" + user + "@example.test").claim("userId", user)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
        HttpResponse<String> response = http.send(HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("query", query)))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static JsonNode ok(JsonNode body) {
        assertThat(body.has("errors")).as(body.toString()).isFalse();
        return body.path("data");
    }

    private static void assertRefused(JsonNode body, String message) {
        assertThat(body.path("errors")).as(body.toString()).hasSize(1);
        assertThat(body.path("errors").get(0).path("message").asText()).isEqualTo(message);
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(STUB_THREADS);
            server.createContext("/internal/sellers/me", exchange -> answer(exchange,
                    "{\"id\":5,\"userId\":1005,\"storeName\":\"s\",\"active\":true}"));
            server.createContext("/internal/carts/me", exchange -> answer(exchange, "{\"items\":[{\"productId\":1,"
                    + "\"productName\":\"p\",\"quantity\":1,\"unitPrice\":10.00,\"sellerProfileId\":5,"
                    + "\"cartItemId\":1,\"revision\":0}],\"total\":10.00}"));
            server.createContext("/internal/inventory/validate", exchange -> {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void answer(com.sun.net.httpserver.HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static MySQLContainer<?> startMySql() {
        MySQLContainer<?> mysql = new MySQLContainer<>(
                DockerImageName.parse("mysql:8.4").asCompatibleSubstituteFor("mysql"))
                .withReuse(false)
                .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withMemory(1024L * 1024 * 1024).withMemorySwap(1024L * 1024 * 1024)
                        .withPublishAllPorts(false)
                        .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), new ExposedPort(3306))));
        mysql.start(); // Testcontainers removes it when the JVM exits
        return mysql;
    }
}
