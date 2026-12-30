package com.jade.marketplace.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Order history over real HTTP against the running application and real MySQL 8.4 with the production migrations
 * and settings (Open Session in View off). Rows are inserted with plain SQL and the test holds no transaction or
 * persistence context, so nothing here can load a relationship on the application's behalf. Every other service
 * is unreachable: history must not depend on the catalog or on the seller still being active.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrderHistoryMySqlIT {

    private static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long ALICE = 101;
    private static final long BOB = 202;
    private static final long ADMIN = 1;

    private static final String ORDER_FIELDS = "id status totalAmount createdAt "
            + "items { id quantity unitPrice product { id name price } order { id } } "
            + "shippingAddress { recipientName street city }";

    private static final MySQLContainer<?> MYSQL = startMySql();

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
        // the test classpath also carries other services' migrations
        registry.add("spring.flyway.locations",
                () -> "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath());
        registry.add("spring.jpa.properties.hibernate.session_factory.statement_inspector", Sql.class::getName);
        registry.add("jwt.secret", () -> JWT);
        registry.add("internal-auth.signing-key",
                () -> "test-only-synthetic-internal-key-order-service-0123456789abcdef");
        registry.add("internal-auth.callers.seller-service",
                () -> "test-only-synthetic-internal-key-seller-service-0123456789abcdef");
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:1");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("spring.kafka.admin.auto-create", () -> "false");
        for (String service : List.of("cart", "inventory", "seller", "notification", "payment", "auth")) {
            registry.add("services." + service + "-service.url", () -> "http://localhost:1");
        }
    }

    @BeforeEach
    void emptyTables() {
        for (String table : List.of("order_items", "orders", "shipping_addresses")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    // ---- reading ----

    @Test
    void buyerReadsOneOrderWithItsItemsAndAddress() throws Exception {
        long order = order(ALICE, "SHIPPED", 1, line(30, "Bear", 5, 2, "10.00"), line(31, "Fox", 6, 1, "4.50"));

        JsonNode found = ok(query("{ findById(id: " + order + ") { " + ORDER_FIELDS + " } }", ALICE, "BUYER"))
                .path("findById");

        assertThat(found.path("id").asLong()).isEqualTo(order);
        assertThat(found.path("status").asText()).isEqualTo("SHIPPED");
        assertThat(lines(found)).containsExactlyInAnyOrder("30 Bear x2 @10.0", "31 Fox x1 @4.5");
        found.path("items").forEach(item -> assertThat(item.path("order").path("id").asLong()).isEqualTo(order));
        assertThat(found.path("shippingAddress").path("street").asText()).isEqualTo(order + " Main");
        // the API does not expose the seller of a line: check the stored snapshot is as written
        assertThat(jdbc.queryForList("SELECT seller_profile_id FROM order_items WHERE order_id = ? ORDER BY product_id",
                Long.class, order)).containsExactly(5L, 6L);
    }

    @Test
    void buyerListsOnlyTheirOwnOrdersNewestFirstWithoutDuplicates() throws Exception {
        long older = order(ALICE, "DELIVERED", 1, line(30, "Bear", 5, 1, "10.00"), line(31, "Fox", 6, 1, "4.50"),
                line(32, "Owl", 7, 3, "2.00"));
        order(BOB, "CONFIRMED", 2, line(40, "Secret", 5, 1, "99.00"));
        long newer = order(ALICE, "PENDING", 3, line(30, "Bear", 5, 4, "10.00"), line(31, "Fox", 6, 1, "4.50"));

        JsonNode orders = ok(query("{ findAllOrders { " + ORDER_FIELDS + " } }", ALICE, "BUYER"))
                .path("findAllOrders");

        assertThat(ids(orders)).containsExactly(newer, older);
        assertThat(lines(orders.get(0))).containsExactlyInAnyOrder("30 Bear x4 @10.0", "31 Fox x1 @4.5");
        assertThat(lines(orders.get(1))).containsExactlyInAnyOrder("30 Bear x1 @10.0", "31 Fox x1 @4.5",
                "32 Owl x3 @2.0");
        assertThat(orders.get(1).path("shippingAddress").path("street").asText()).isEqualTo(older + " Main");
        assertThat(orders.toString()).doesNotContain("Secret");
    }

    @Test
    void anAdminReadsEveryOrderNewestFirst() throws Exception {
        long alices = order(ALICE, "PENDING", 1, line(30, "Bear", 5, 1, "10.00"), line(31, "Fox", 6, 1, "4.50"));
        long bobs = order(BOB, "PENDING", 2, line(40, "Owl", 7, 1, "2.00"));

        JsonNode all = ok(query("{ findAllOrders { " + ORDER_FIELDS + " } }", ADMIN, "ADMIN")).path("findAllOrders");
        assertThat(ids(all)).containsExactly(bobs, alices);
        assertThat(lines(all.get(1))).hasSize(2);
        assertThat(ok(query("{ findById(id: " + alices + ") { items { product { name } } } }", ADMIN, "ADMIN"))
                .path("findById").path("items")).hasSize(2);
    }

    @Test
    void anOrderWithoutAnAddressIsStillListed() throws Exception {
        long order = order(ALICE, "CANCELLED", 1, line(30, "Bear", 5, 1, "10.00"));
        jdbc.update("UPDATE orders SET shipping_address_id = NULL WHERE id = ?", order);

        JsonNode found = ok(query("{ findAllOrders { " + ORDER_FIELDS + " } }", ALICE, "BUYER"))
                .path("findAllOrders").get(0);

        assertThat(found.path("shippingAddress").isNull()).isTrue();
        assertThat(lines(found)).hasSize(1);
    }

    @Test
    void theShippingAddressLoadsWithoutTheItems() throws Exception {
        long order = order(ALICE, "PENDING", 1, line(30, "Bear", 5, 1, "10.00"));

        for (String query : List.of("{ findById(id: " + order + ") { shippingAddress { street } } }",
                "{ findAllOrders { shippingAddress { street } } }")) {
            assertThat(ok(query(query, ALICE, "BUYER")).toString()).as(query).contains(order + " Main");
        }
    }

    // ---- refusals ----

    @Test
    void anotherBuyerMissingOrdersAndAnonymousCallersGetNothing() throws Exception {
        long alices = order(ALICE, "PENDING", 1, line(30, "Bear", 5, 1, "10.00"));
        String one = "{ findById(id: " + alices + ") { items { product { name } } } }";

        assertRefused(query(one, BOB, "BUYER"), "You do not have permission to view order with id: " + alices);
        assertThat(ok(query("{ findAllOrders { id } }", BOB, "BUYER")).path("findAllOrders")).isEmpty();
        assertRefused(query("{ findById(id: 999999) { id } }", ALICE, "BUYER"),
                "Cannot find order by its id: 999999");
        assertRefused(query(one, null, null), "Access Denied");
        assertRefused(query("{ findAllOrders { items { product { name } } } }", null, null), "Access Denied");
    }

    // ---- the other read that returns an order ----

    @Test
    void cancellingReturnsTheOrderWithItsItems() throws Exception {
        long order = order(ALICE, "CONFIRMED", 1, line(30, "Bear", 5, 2, "10.00"));

        JsonNode cancelled = ok(query("mutation { cancelOrder(id: " + order + ") { " + ORDER_FIELDS + " } }", ALICE,
                "BUYER")).path("cancelOrder");

        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(lines(cancelled)).containsExactly("30 Bear x2 @10.0");
        assertThat(cancelled.path("shippingAddress").path("city").asText()).isEqualTo("Columbus");
    }

    // ---- query count ----

    @Test
    void listingDoesNotIssueMoreStatementsForMoreOrders() throws Exception {
        order(ALICE, "PENDING", 1, line(30, "Bear", 5, 1, "10.00"), line(31, "Fox", 6, 1, "4.50"));
        String list = "{ findAllOrders { " + ORDER_FIELDS + " } }";
        long one = statements(list, ALICE, "BUYER");

        for (int i = 2; i <= 6; i++) {
            order(ALICE, "PENDING", i, line(30, "Bear", 5, 1, "10.00"), line(31, "Fox", 6, 1, "4.50"));
        }

        assertThat(statements(list, ALICE, "BUYER")).isEqualTo(one).isEqualTo(1);
        assertThat(statements(list, ADMIN, "ADMIN")).isEqualTo(1);
        long any = jdbc.queryForObject("SELECT MIN(id) FROM orders", Long.class);
        assertThat(statements("{ findById(id: " + any + ") { " + ORDER_FIELDS + " } }", ALICE, "BUYER")).isEqualTo(1);
    }

    // ---- helpers ----

    private record Line(long product, String name, long seller, int quantity, String price) {
    }

    private static Line line(long product, String name, long seller, int quantity, String price) {
        return new Line(product, name, seller, quantity, price);
    }

    /** Orders are dated by {@code minute}, so the expected sorting does not depend on insertion speed. */
    private long order(long buyer, String status, int minute, Line... lines) {
        LocalDateTime at = LocalDateTime.of(2026, 1, 1, 12, minute);
        long address = insert("INSERT INTO shipping_addresses (user_id, recipient_name, street, city, state,"
                + " postal_code, country, created_at) VALUES (?, 'R', 'x', 'Columbus', 'OH', '43000', 'US', ?)",
                buyer, at);
        long order = insert("INSERT INTO orders (buyer_id, shipping_address_id, status, total_amount, created_at)"
                + " VALUES (?, ?, ?, 10.00, ?)", buyer, address, status, at);
        jdbc.update("UPDATE shipping_addresses SET street = ? WHERE id = ?", order + " Main", address);
        for (Line line : lines) {
            jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, seller_profile_id, quantity,"
                    + " unit_price) VALUES (?, ?, ?, ?, ?, ?)", order, line.product(), line.name(), line.seller(),
                    line.quantity(), line.price());
        }
        return order;
    }

    private long insert(String sql, Object... args) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }

    private long statements(String query, long user, String role) throws Exception {
        Sql.SEEN.clear();
        ok(query(query, user, role));
        return Sql.SEEN.size();
    }

    /** Records the SQL on the order tables issued while serving a request, not by the background pollers. */
    public static class Sql implements StatementInspector {

        static final List<String> SEEN = new CopyOnWriteArrayList<>();

        @Override
        public String inspect(String sql) {
            if (Thread.currentThread().getName().contains("-exec-")
                    && (sql.contains("orders") || sql.contains("order_items") || sql.contains("shipping_addresses"))) {
                SEEN.add(sql);
            }
            return sql;
        }
    }

    private JsonNode query(String query, Long user, String role) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("query", query))));
        if (user != null) {
            request.header("Authorization", "Bearer " + Jwts.builder().subject("u" + user + "@example.test")
                    .claim("userId", user).claim("roles", List.of("ROLE_" + role))
                    .expiration(Date.from(Instant.now().plusSeconds(300)))
                    .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact());
        }
        HttpResponse<String> response = HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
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
        assertThat(body.path("data").isNull() || body.path("data").isMissingNode()).isTrue();
    }

    private static List<Long> ids(JsonNode orders) {
        List<Long> ids = new ArrayList<>();
        orders.forEach(order -> ids.add(order.path("id").asLong()));
        return ids;
    }

    private static List<String> lines(JsonNode order) {
        List<String> lines = new ArrayList<>();
        order.path("items").forEach(item -> lines.add(item.path("product").path("id").asText() + " "
                + item.path("product").path("name").asText() + " x" + item.path("quantity").asInt() + " @"
                + item.path("unitPrice").asDouble()));
        return lines;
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
