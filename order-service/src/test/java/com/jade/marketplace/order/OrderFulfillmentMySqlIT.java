package com.jade.marketplace.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import com.jade.internalauth.InternalServiceTokens;
import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Per-seller fulfilment over real HTTP against the running application and real MySQL 8.4 with the production
 * migrations. seller-service, cart-service and inventory-service are loopback stubs; events are read from the
 * outbox table (no broker is running). Synthetic identities only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrderFulfillmentMySqlIT {

    private static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long BUYER = 101;
    private static final long ADMIN = 1;
    /** Seller profile n belongs to user 1000 + n. */
    private static final long A = 5;
    private static final long B = 6;
    private static final long STRANGER = 9;
    private static final int RACES = 20;

    private static final AtomicInteger BUYER_LOOKUPS = new AtomicInteger();
    private static final Set<Long> CLOSED = ConcurrentHashMap.newKeySet();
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
        // the test classpath also carries other services' migrations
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
        for (String service : List.of("auth", "cart", "inventory", "seller")) {
            registry.add("services." + service + "-service.url", () -> stub);
        }
        for (String service : List.of("notification", "payment")) {
            registry.add("services." + service + "-service.url", () -> "http://localhost:1");
        }
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
        STUB_THREADS.shutdownNow();
    }

    @Autowired
    private OrderStatusConsumer consumer;

    @BeforeEach
    void emptyTables() {
        CLOSED.clear();
        BUYER_LOOKUPS.set(0);
        for (String table : List.of("order_fulfillments", "order_items", "outbox_events", "checkout_requests",
                "orders", "shipping_addresses")) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"
                    + " AND table_name = ?", Integer.class, table) == 1) {
                jdbc.update("DELETE FROM " + table);
            }
        }
    }

    // ---- the defect: one seller acting for another ----

    @Test
    void oneSellerShippingDoesNotShipTheOtherSellersItems() throws Exception {
        long order = order("CONFIRMED", A, B);

        ok(ship(order, A));

        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(events("order-shipped")).isEmpty();
        assertThat(fulfillments(order)).containsExactly("5 SHIPPED", "6 PENDING");
    }

    // ---- ordinary progress ----

    @Test
    void aSingleSellerOrderBehavesAsBefore() throws Exception {
        long order = order("CONFIRMED", A);

        assertThat(ok(ship(order, A)).at("/markOrderShipped/status").asText()).isEqualTo("SHIPPED");
        assertThat(events("order-shipped")).containsExactly(payload(order));
        assertRefused(ship(order, A), "Only CONFIRMED orders can be marked as SHIPPED");

        assertThat(ok(deliver(order, A)).at("/markOrderDelivered/status").asText()).isEqualTo("DELIVERED");
        assertThat(events("order-delivered")).containsExactly(payload(order));
        assertRefused(deliver(order, A), "Only SHIPPED orders can be marked as DELIVERED");
        assertThat(events("order-shipped")).hasSize(1);
        assertThat(events("order-delivered")).hasSize(1);
    }

    @Test
    void severalProductsOfOneSellerAreOneFulfilment() throws Exception {
        long order = order("CONFIRMED", A, A, A);

        ok(ship(order, A));

        assertThat(fulfillments(order)).containsExactly("5 SHIPPED");
        assertThat(status(order)).isEqualTo("SHIPPED");
    }

    @Test
    void theOrderMovesOnlyWhenEverySellerHas() throws Exception {
        long order = order("CONFIRMED", A, B);

        ok(ship(order, A));
        ok(deliver(order, A)); // A may finish while B has not shipped
        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(fulfillments(order)).containsExactly("5 DELIVERED", "6 PENDING");
        assertThat(events("order-shipped")).isEmpty();
        assertThat(events("order-delivered")).isEmpty();

        ok(ship(order, B));
        assertThat(status(order)).isEqualTo("SHIPPED");
        assertThat(events("order-shipped")).containsExactly(payload(order));
        assertThat(events("order-delivered")).isEmpty();

        ok(deliver(order, B));
        assertThat(status(order)).isEqualTo("DELIVERED");
        assertThat(events("order-shipped")).hasSize(1);
        assertThat(events("order-delivered")).containsExactly(payload(order));
    }

    @Test
    void aClosedSellerStillFulfilsTheirOwnPart() throws Exception {
        long order = order("CONFIRMED", A, B);
        CLOSED.add(A);

        ok(ship(order, A));
        ok(deliver(order, A));

        assertThat(fulfillments(order)).containsExactly("5 DELIVERED", "6 PENDING");
    }

    // ---- refusals ----

    @Test
    void onlyASellerInTheOrderCanMoveItAndOnlyInSequence() throws Exception {
        long order = order("CONFIRMED", A, B);

        String notTheirs = "Cannot find order by its id: " + order;
        assertRefused(ship(order, STRANGER), notTheirs);
        assertRefused(deliver(order, STRANGER), notTheirs);
        for (String role : List.of("BUYER", "ADMIN")) {
            long user = role.equals("ADMIN") ? ADMIN : BUYER;
            assertRefused(query("mutation { markOrderShipped(id: " + order + ") { id } }", user, role),
                    "Access Denied");
            assertRefused(query("mutation { markOrderDelivered(id: " + order + ") { id } }", user, role),
                    "Access Denied");
        }
        assertRefused(deliver(order, A), "Only SHIPPED orders can be marked as DELIVERED");
        ok(ship(order, A));
        assertRefused(ship(order, A), "Your items in this order have already been shipped");
        ok(deliver(order, A));
        assertRefused(deliver(order, A), "Your items in this order have already been delivered");
        assertRefused(ship(order, A), "Your items in this order have already been shipped");
        assertThat(fulfillments(order)).containsExactly("5 DELIVERED", "6 PENDING");
        assertThat(events("order-shipped")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "PENDING", "PROCESSING", "CANCELLED" })
    void anUnconfirmedOrCancelledOrderCannotBeShippedOrDelivered(String status) throws Exception {
        long order = order(status, A);

        assertRefused(ship(order, A), "Only CONFIRMED orders can be marked as SHIPPED");
        assertRefused(deliver(order, A), "Only SHIPPED orders can be marked as DELIVERED");

        assertThat(status(order)).isEqualTo(status);
        assertThat(events("order-shipped")).isEmpty();
    }

    // ---- cancellation ----

    @Test
    void anOrderNobodyHasShippedCanBeCancelled() throws Exception {
        long order = order("CONFIRMED", A, B);

        ok(cancel(order, BUYER, "BUYER"));

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(events("order-cancelled")).hasSize(1);
        assertRefused(ship(order, A), "Only CONFIRMED orders can be marked as SHIPPED");
    }

    @Test
    void onceAnySellerHasShippedTheOrderCannotBeCancelled() throws Exception {
        long order = order("CONFIRMED", A, B);
        ok(ship(order, A));

        String refusal = "Order cannot be cancelled after a seller has shipped";
        assertRefused(cancel(order, BUYER, "BUYER"), refusal);
        ok(deliver(order, A));
        assertRefused(cancel(order, BUYER, "BUYER"), refusal);
        assertRefused(cancel(order, BUYER, "SELLER"), refusal);

        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(events("order-cancelled")).isEmpty();
    }

    // ---- what a seller gets back ----

    /** Everything a seller can select, written with an alias and fragments as a client might. */
    private static final String SELLER_FIELDS = """
            { ...Summary lines: items { ...Line } shippingAddress { ... on SellerShippingAddress {
                recipientName street city state postalCode country phone } } }
            }
            fragment Summary on SellerFulfillment { id status fulfillmentStatus subtotal }
            fragment Line on SellerFulfillmentItem { quantity unitPrice product { id name price } }
            """;

    @Test
    void shipAndDeliverAnswerWithTheSellersOwnPartOnly() throws Exception {
        long order = order("CONFIRMED", A, B, A);

        JsonNode shipped = ok(query("mutation { markOrderShipped(id: " + order + ") " + SELLER_FIELDS, 1000 + A,
                "SELLER")).path("markOrderShipped");

        assertThat(shipped).isEqualTo(JSON.readTree("""
                {"id": "%d", "status": "CONFIRMED", "fulfillmentStatus": "SHIPPED", "subtotal": 20.0,
                 "lines": [{"quantity": 1, "unitPrice": 10.0, "product": {"id": "%d", "name": "item-5-0",
                              "price": 10.0}},
                           {"quantity": 1, "unitPrice": 10.0, "product": {"id": "%d", "name": "item-5-2",
                              "price": 10.0}}],
                 "shippingAddress": %s}
                """.formatted(order, productId(order, "item-5-0"), productId(order, "item-5-2"), address())));
        JsonNode delivered = ok(query("mutation { markOrderDelivered(id: " + order + ") " + SELLER_FIELDS, 1000 + A,
                "SELLER")).path("markOrderDelivered");
        assertThat(delivered.path("fulfillmentStatus").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(delivered.path("subtotal").asDouble()).isEqualTo(20.0);
        assertThat(delivered.toString()).doesNotContain("item-6");

        JsonNode last = ok(query("mutation { markOrderShipped(id: " + order + ") " + SELLER_FIELDS, 1000 + B,
                "SELLER")).path("markOrderShipped");
        assertThat(last.path("status").asText()).isEqualTo("SHIPPED");
        assertThat(last.path("subtotal").asDouble()).isEqualTo(10.0);
        assertThat(last.toString()).contains("item-6-1").doesNotContain("item-5");
    }

    @Test
    void aSingleSellerSeesTheWholeOrderAsTheirPart() throws Exception {
        long order = order("CONFIRMED", A, A);

        JsonNode shipped = ok(query("mutation { markOrderShipped(id: " + order + ") " + SELLER_FIELDS, 1000 + A,
                "SELLER")).path("markOrderShipped");

        assertThat(shipped.path("status").asText()).isEqualTo("SHIPPED");
        assertThat(shipped.path("subtotal").asDouble()).isEqualTo(20.0);
        assertThat(shipped.path("lines")).hasSize(2);
    }

    /** The allow list: a field added anywhere reachable from a seller response has to be added here on purpose. */
    @Test
    void nothingElseIsReachableFromTheSellerResponses() throws Exception {
        JsonNode mutations = ok(query("{ __type(name: \"Mutation\") { fields { name type { ofType { name } } } } }",
                1000 + A, "SELLER")).at("/__type/fields");
        for (JsonNode field : mutations) {
            if (field.path("name").asText().startsWith("markOrder")) {
                assertThat(field.at("/type/ofType/name").asText()).isEqualTo("SellerFulfillment");
            }
        }
        JsonNode queries = ok(query("{ __type(name: \"Query\") { fields { name type { ofType { name } } } } }",
                1000 + A, "SELLER")).at("/__type/fields");
        assertThat(queries).anySatisfy(field -> {
            assertThat(field.path("name").asText()).isEqualTo("sellerFulfillment");
            assertThat(field.at("/type/ofType/name").asText()).isEqualTo("SellerFulfillment");
        });
        Map<String, Set<String>> reachable = new TreeMap<>();
        collectObjectTypes("SellerFulfillment", reachable);

        assertThat(reachable).isEqualTo(Map.of(
                "SellerFulfillment", Set.of("id", "status", "fulfillmentStatus", "items", "subtotal",
                        "shippingAddress"),
                "SellerFulfillmentItem", Set.of("quantity", "unitPrice", "product"),
                "Product", Set.of("id", "name", "price"),
                "SellerShippingAddress", Set.of("recipientName", "street", "city", "state", "postalCode", "country",
                        "phone")));
    }

    private void collectObjectTypes(String type, Map<String, Set<String>> found) throws Exception {
        String ref = "name kind ofType { name kind ofType { name kind ofType { name kind } } }";
        JsonNode fields = ok(query("{ __type(name: \"" + type + "\") { fields { name type { " + ref + " } } } }",
                1000 + A, "SELLER")).at("/__type/fields");
        Set<String> names = new HashSet<>();
        found.put(type, names);
        for (JsonNode field : fields) {
            names.add(field.path("name").asText());
            JsonNode target = field.path("type");
            while (!target.path("ofType").isMissingNode() && !target.path("ofType").isNull()) {
                target = target.path("ofType");
            }
            if (target.path("kind").asText().equals("OBJECT") && !found.containsKey(target.path("name").asText())) {
                collectObjectTypes(target.path("name").asText(), found);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ buyer { email } }",
            "{ id who: buyer { email firstName lastName roles createdAt } }",
            "{ buyerId }",
            "{ totalAmount }",
            "{ createdAt }",
            "{ order { buyer { email } } }",
            "{ items { order { buyer { email } } } }",
            "{ items { sellerProfileId } }",
            "{ shippingAddress { id saved } }",
            "{ ... on Order { buyer { email } } }",
            "{ ...Whole } fragment Whole on Order { totalAmount }",
            "{ items { ... on OrderItem { order { totalAmount } } } }" })
    void aForbiddenSelectionRejectsTheWholeRequestBeforeAnythingHappens(String selection) throws Exception {
        long toShip = order("CONFIRMED", A, B);
        long toDeliver = order("SHIPPED", A, B);

        for (String[] operation : new String[][] { { "mutation", "markOrderShipped(id: " + toShip + ")" },
                { "mutation", "markOrderDelivered(id: " + toDeliver + ")" },
                { "query", "sellerFulfillment(id: " + toShip + ")" } }) {
            String type = operation[0];
            String field = operation[1];
            // fragments are defined after the operation, so the operation closes before them
            String document = type + " { " + field + " " + selection + " }";
            if (selection.contains(" fragment ")) {
                document = type + " { " + field + " " + selection.replace(" fragment ", " } fragment ");
            }
            JsonNode body = query(document, 1000 + A, "SELLER");

            assertThat(body.path("errors")).as(body.toString()).isNotEmpty();
            assertThat(body.at("/errors/0/extensions/classification").asText()).isEqualTo("ValidationError");
            assertThat(body.path("data").isObject()).as(body.toString()).isFalse();
        }

        assertThat(status(toShip)).isEqualTo("CONFIRMED");
        assertThat(status(toDeliver)).isEqualTo("SHIPPED");
        assertThat(fulfillments(toShip)).containsExactly("5 PENDING", "6 PENDING");
        assertThat(fulfillments(toDeliver)).containsExactly("5 SHIPPED", "6 SHIPPED");
        assertThat(events("order-shipped")).isEmpty();
        assertThat(events("order-delivered")).isEmpty();
        assertThat(BUYER_LOOKUPS).hasValue(0);
    }

    @Test
    void onlyBuyersAndAdminsReachTheBuyerAccount() throws Exception {
        long order = order("CONFIRMED", A, B);
        String account = "{ findById(id: " + order + ") { totalAmount buyer { email } items { order { buyer "
                + "{ email } } } shippingAddress { saved isDefault } } }";

        ok(ship(order, A));
        assertRefused(query(account, 1000 + A, "SELLER"), "Cannot find order by its id: " + order);
        assertThat(BUYER_LOOKUPS).hasValue(0); // no seller request asks auth-service about the buyer

        for (String[] caller : new String[][] { { "" + BUYER, "BUYER" }, { "" + ADMIN, "ADMIN" } }) {
            JsonNode found = ok(query(account, Long.parseLong(caller[0]), caller[1])).path("findById");
            assertThat(found.at("/buyer/email").asText()).isEqualTo("buyer@example.test");
            assertThat(found.path("totalAmount").asDouble()).isEqualTo(20.0);
            assertThat(found.path("items")).hasSize(2);
        }
        assertThat(ship(order, ADMIN).path("errors")).isNotEmpty();
    }

    @Test
    void theDashboardFeedCarriesEachSellersOwnProgressAndLines() throws Exception {
        long order = order("CONFIRMED", A, B);
        ok(ship(order, A));

        JsonNode forA = bySeller(A);
        JsonNode forB = bySeller(B);

        assertThat(forA.get(0).path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(forA.get(0).path("fulfillmentStatus").asText()).isEqualTo("SHIPPED");
        assertThat(forB.get(0).path("fulfillmentStatus").asText()).isEqualTo("PENDING");
        assertThat(forA.toString()).contains("item-5-0").doesNotContain("item-6");
    }

    @Test
    void untouchedOrdersArePendingForEverySellerWithOrWithoutRows() throws Exception {
        order("CONFIRMED", A, B);

        assertThat(bySeller(A).get(0).path("fulfillmentStatus").asText()).isEqualTo("PENDING");
        jdbc.update("DELETE FROM order_fulfillments");
        assertThat(bySeller(B).get(0).path("fulfillmentStatus").asText()).isEqualTo("PENDING");
    }

    @Test
    void aMissingRowNeverCountsAsShipped() throws Exception {
        long order = order("CONFIRMED", A, B);
        jdbc.update("DELETE FROM order_fulfillments WHERE order_id = ? AND seller_profile_id = ?", order, B);

        ok(ship(order, A));

        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(events("order-shipped")).isEmpty();
        assertThat(fulfillments(order)).containsExactly("5 SHIPPED", "6 PENDING");
    }

    /** The outbox refuses the event: the status changes written before it must go too. */
    @Test
    void nothingChangesWhenTheEventCannotBeRecorded() throws Exception {
        long order = order("CONFIRMED", A, B);
        ok(ship(order, A));

        refusingEvents("order-shipped", () -> assertThat(ship(order, B).has("errors")).isTrue());
        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(fulfillments(order)).containsExactly("5 SHIPPED", "6 PENDING");

        ok(ship(order, B));
        ok(deliver(order, A));
        refusingEvents("order-delivered", () -> assertThat(deliver(order, B).has("errors")).isTrue());
        assertThat(status(order)).isEqualTo("SHIPPED");
        assertThat(fulfillments(order)).containsExactly("5 DELIVERED", "6 SHIPPED");

        long other = order("CONFIRMED", A, B);
        refusingEvents("order-cancelled",
                () -> assertThat(cancel(other, BUYER, "BUYER").has("errors")).isTrue());
        assertThat(status(other)).isEqualTo("CONFIRMED");
        assertThat(events("order-cancelled")).isEmpty();
    }

    /** Checkout outcomes delivered late must not move an order that a seller has started on. */
    @Test
    void lateCheckoutEventsLeaveAPartlyShippedOrderAlone() throws Exception {
        long order = order("CONFIRMED", A, B);
        ok(ship(order, A));

        consumer.handleInventoryReserved(new InventoryReservedEvent(order, BUYER, BigDecimal.TEN));
        consumer.handleInventoryReservationFailed(new InventoryReservationFailedEvent(order, BUYER, "late"));
        consumer.handlePaymentFailed(new PaymentFailedEvent(order, BUYER, "late"));
        consumer.handlePaymentProcessed(new PaymentProcessedEvent(1L, order, BUYER, BigDecimal.TEN));

        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(fulfillments(order)).containsExactly("5 SHIPPED", "6 PENDING");
        assertThat(events("order-cancelled")).isEmpty();
        assertThat(events("order-confirmed")).isEmpty();
    }

    // ---- reading before acting ----

    @Test
    void aSellerReadsTheirPartAndTheAddressBeforeShippingIt() throws Exception {
        long order = order("CONFIRMED", A, B, A);

        JsonNode found = ok(read(order, A)).path("sellerFulfillment");

        assertThat(found).isEqualTo(JSON.readTree("""
                {"id": "%d", "status": "CONFIRMED", "fulfillmentStatus": "PENDING", "subtotal": 20.0,
                 "lines": [{"quantity": 1, "unitPrice": 10.0, "product": {"id": "%d", "name": "item-5-0",
                              "price": 10.0}},
                           {"quantity": 1, "unitPrice": 10.0, "product": {"id": "%d", "name": "item-5-2",
                              "price": 10.0}}],
                 "shippingAddress": %s}
                """.formatted(order, productId(order, "item-5-0"), productId(order, "item-5-2"), address())));
        JsonNode other = ok(read(order, B)).path("sellerFulfillment");
        assertThat(other.path("subtotal").asDouble()).isEqualTo(10.0);
        assertThat(other.toString()).contains("item-6-1").doesNotContain("item-5");

        long single = order("CONFIRMED", A, A);
        assertThat(ok(read(single, A)).at("/sellerFulfillment/subtotal").asDouble()).isEqualTo(20.0);
    }

    @ParameterizedTest
    @CsvSource({ "PENDING,PENDING,false", "PROCESSING,PENDING,false", "CONFIRMED,PENDING,true",
            "SHIPPED,SHIPPED,true", "DELIVERED,DELIVERED,false", "CANCELLED,PENDING,false" })
    void theAddressIsShownOnlyWhileThereIsSomethingToDeliver(String status, String progress, boolean shown)
            throws Exception {
        long order = order(status, A, B);

        JsonNode found = ok(read(order, A)).path("sellerFulfillment");

        assertThat(found.path("status").asText()).isEqualTo(status);
        assertThat(found.path("fulfillmentStatus").asText()).isEqualTo(progress);
        assertThat(found.path("lines")).hasSize(1); // the history stays
        assertThat(found.path("subtotal").asDouble()).isEqualTo(10.0);
        assertThat(found.path("shippingAddress").isNull()).isEqualTo(!shown);
    }

    @Test
    void theAddressGoesWhenThatSellerHasDeliveredInTheQueryAndTheResponsesAlike() throws Exception {
        long order = order("CONFIRMED", A, B);

        JsonNode shipped = ok(query("mutation { markOrderShipped(id: " + order + ") " + SELLER_FIELDS, 1000 + A,
                "SELLER")).path("markOrderShipped");
        assertThat(shipped.path("shippingAddress").isNull()).isFalse();
        assertThat(ok(read(order, A)).path("sellerFulfillment")).isEqualTo(shipped);

        JsonNode delivered = ok(query("mutation { markOrderDelivered(id: " + order + ") " + SELLER_FIELDS, 1000 + A,
                "SELLER")).path("markOrderDelivered");
        assertThat(delivered.path("shippingAddress").isNull()).isTrue();
        assertThat(ok(read(order, A)).path("sellerFulfillment")).isEqualTo(delivered);
        // the other seller still has to send theirs
        assertThat(ok(read(order, B)).at("/sellerFulfillment/shippingAddress").isNull()).isFalse();
    }

    @Test
    void aClosedSellerCanStillReadWhatTheyHaveToSend() throws Exception {
        long order = order("CONFIRMED", A, B);
        CLOSED.add(A);

        assertThat(ok(read(order, A)).at("/sellerFulfillment/shippingAddress").isNull()).isFalse();
    }

    @Test
    void readingChangesNothingAndAsksNothingAboutTheBuyer() throws Exception {
        long order = order("CONFIRMED", A, B);
        long old = order("SHIPPED", A, B);
        jdbc.update("DELETE FROM order_fulfillments WHERE order_id = ?", old);

        assertThat(ok(read(old, A)).at("/sellerFulfillment/fulfillmentStatus").asText()).isEqualTo("SHIPPED");
        ok(read(order, A));

        assertThat(fulfillments(old)).isEmpty(); // not filled in by a read
        assertThat(fulfillments(order)).containsExactly("5 PENDING", "6 PENDING");
        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class)).isZero();
        assertThat(BUYER_LOOKUPS).hasValue(0);
    }

    @Test
    void buyersAdminsAndStrangersToTheSystemAreNotSellers() throws Exception {
        long order = order("CONFIRMED", A, B);
        String document = "{ sellerFulfillment(id: " + order + ") { id } }";

        assertRefused(query(document, BUYER, "BUYER"), "Access Denied");
        assertRefused(query(document, ADMIN, "ADMIN"), "Access Denied");
        HttpResponse<String> anonymous = http.send(HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("query", document))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(anonymous.body()).doesNotContain("sellerFulfillment\":{");
        assertThat(anonymous.statusCode() != 200 || JSON.readTree(anonymous.body()).has("errors")).isTrue();
    }

    /** Someone else's order and no order at all must not be told apart, by any operation that takes an order id. */
    @Test
    void anotherPartysOrderAnswersExactlyLikeAMissingOne() throws Exception {
        long order = order("CONFIRMED", A, B);
        long missing = order + 1000;
        Object[][] operations = {
                { "{ sellerFulfillment(id: %d) { id } }", 1000 + STRANGER, "SELLER" },
                { "mutation { markOrderShipped(id: %d) { id } }", 1000 + STRANGER, "SELLER" },
                { "mutation { markOrderDelivered(id: %d) { id } }", 1000 + STRANGER, "SELLER" },
                { "{ findById(id: %d) { id } }", 1000 + A, "SELLER" },
                { "mutation { cancelOrder(id: %d) { id } }", 1000 + A, "SELLER" },
                { "{ paymentByOrder(orderId: %d) { id } }", 1000 + A, "SELLER" } };

        for (Object[] operation : operations) {
            JsonNode theirs = query(((String) operation[0]).formatted(order), (long) operation[1],
                    (String) operation[2]);
            JsonNode none = query(((String) operation[0]).formatted(missing), (long) operation[1],
                    (String) operation[2]);

            assertRefused(theirs, "Cannot find order by its id: " + order);
            assertThat(theirs.toString().replace(String.valueOf(order), "N"))
                    .isEqualTo(none.toString().replace(String.valueOf(missing), "N"));
        }
        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(fulfillments(order)).containsExactly("5 PENDING", "6 PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class)).isZero();
    }

    // ---- creation and older data ----

    @Test
    void checkoutRecordsOneFulfilmentPerSeller() throws Exception {
        JsonNode placed = ok(query("mutation { placeOrder(idempotencyKey: \"checkout-0001\", request: {recipientName: "
                + "\"R\", street: \"S\", city: \"C\", state: \"OH\", postalCode: \"1\", country: \"US\", "
                + "phone: \"1\", saveAddress: false}) { id } }", BUYER, "BUYER"));

        JsonNode replayed = ok(query("mutation { placeOrder(idempotencyKey: \"checkout-0001\", request: "
                + "{recipientName: \"R\", street: \"S\", city: \"C\", state: \"OH\", postalCode: \"1\", "
                + "country: \"US\", phone: \"1\", saveAddress: false}) { id } }", BUYER, "BUYER"));

        assertThat(replayed).isEqualTo(placed);
        assertThat(fulfillments(placed.at("/placeOrder/id").asLong())).containsExactly("5 PENDING", "6 PENDING");
    }

    /** As an older release leaves them, for example after a rollback: a status but no fulfilment rows. */
    @Test
    void anOrderWithoutFulfilmentRowsFollowsItsStatus() throws Exception {
        long confirmed = order("CONFIRMED", A, B);
        long shipped = order("SHIPPED", A, B);
        jdbc.update("DELETE FROM order_fulfillments");

        ok(ship(confirmed, A));
        assertThat(status(confirmed)).isEqualTo("CONFIRMED");
        assertRefused(ship(shipped, A), "Only CONFIRMED orders can be marked as SHIPPED");
        ok(deliver(shipped, A));
        assertThat(status(shipped)).isEqualTo("SHIPPED");
        ok(deliver(shipped, B));
        assertThat(status(shipped)).isEqualTo("DELIVERED");
        assertThat(events("order-shipped")).isEmpty(); // it was already shipped
        assertThat(events("order-delivered")).hasSize(1);
    }

    // ---- concurrency ----

    @Test
    void cancellationAndShipmentNeverBothSucceed() throws Exception {
        int cancelled = 0;
        for (int i = 0; i < RACES; i++) {
            long order = order("CONFIRMED", A, B);

            List<JsonNode> answers = together(() -> ship(order, A), () -> cancel(order, BUYER, "BUYER"));

            boolean shipped = !answers.get(0).has("errors");
            assertThat(answers.get(1).has("errors")).as("exactly one wins: " + answers).isEqualTo(shipped);
            assertThat(status(order)).isEqualTo(shipped ? "CONFIRMED" : "CANCELLED");
            assertThat(fulfillments(order)).containsExactly(shipped ? "5 SHIPPED" : "5 PENDING", "6 PENDING");
            cancelled += shipped ? 0 : 1;
        }
        assertThat(events("order-cancelled")).hasSize(cancelled);
        assertThat(events("order-shipped")).isEmpty();
    }

    @Test
    void sellersFinishingTogetherMoveTheOrderOnce() throws Exception {
        for (int i = 0; i < RACES; i++) {
            long order = order("CONFIRMED", A, B);

            together(() -> ship(order, A), () -> ship(order, B)).forEach(OrderFulfillmentMySqlIT::ok);
            assertThat(status(order)).isEqualTo("SHIPPED");
            together(() -> deliver(order, A), () -> deliver(order, B)).forEach(OrderFulfillmentMySqlIT::ok);
            assertThat(status(order)).isEqualTo("DELIVERED");
            assertThat(fulfillments(order)).containsExactly("5 DELIVERED", "6 DELIVERED");
        }
        assertThat(events("order-shipped")).hasSize(RACES);
        assertThat(events("order-delivered")).hasSize(RACES);
    }

    @Test
    void sellersCreatingTheMissingRowsTogetherNeitherFailNorDuplicate() throws Exception {
        for (int i = 0; i < RACES; i++) {
            long order = order("CONFIRMED", A, B);
            jdbc.update("DELETE FROM order_fulfillments WHERE order_id = ?", order);

            together(() -> ship(order, A), () -> ship(order, B)).forEach(OrderFulfillmentMySqlIT::ok);

            assertThat(status(order)).isEqualTo("SHIPPED");
            assertThat(fulfillments(order)).containsExactly("5 SHIPPED", "6 SHIPPED");
        }
        assertThat(events("order-shipped")).hasSize(RACES);
    }

    @Test
    void theSameRequestSentTwiceAtOnceSucceedsOnce() throws Exception {
        for (int i = 0; i < RACES; i++) {
            long order = order("CONFIRMED", A, B);
            jdbc.update("DELETE FROM order_fulfillments WHERE order_id = ?", order); // both would create the row

            List<JsonNode> answers = together(() -> ship(order, A), () -> ship(order, A));

            assertThat(answers.stream().filter(answer -> !answer.has("errors"))).as(answers.toString()).hasSize(1);
            assertThat(fulfillments(order)).containsExactly("5 SHIPPED", "6 PENDING");
        }
    }

    // ---- helpers ----

    private interface Call {
        JsonNode get() throws Exception;
    }

    private static List<JsonNode> together(Call first, Call second) {
        CyclicBarrier start = new CyclicBarrier(2);
        List<CompletableFuture<JsonNode>> calls = new ArrayList<>();
        for (Call call : List.of(first, second)) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                    return call.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        return calls.stream().map(CompletableFuture::join).toList();
    }

    /** One line of 10.00 per entry of {@code sellers}, with a fulfilment row per seller as checkout writes them. */
    private long order(String status, long... sellers) {
        LocalDateTime now = LocalDateTime.now();
        long address = insert("INSERT INTO shipping_addresses (user_id, recipient_name, street, city, state,"
                + " postal_code, country, created_at) VALUES (?, 'R', 'S', 'Columbus', 'OH', '1', 'US', ?)", BUYER,
                now);
        long order = insert("INSERT INTO orders (buyer_id, shipping_address_id, status, total_amount, created_at)"
                + " VALUES (?, ?, ?, ?, ?)", BUYER, address, status, sellers.length * 10, now);
        for (int i = 0; i < sellers.length; i++) {
            jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, seller_profile_id, quantity,"
                    + " unit_price) VALUES (?, ?, ?, ?, 1, 10.00)", order, 30 + i, "item-" + sellers[i] + "-" + i,
                    sellers[i]);
        }
        if (hasTable("order_fulfillments")) {
            String initial = status.equals("SHIPPED") || status.equals("DELIVERED") ? status : "PENDING";
            jdbc.update("INSERT INTO order_fulfillments (order_id, seller_profile_id, status)"
                    + " SELECT DISTINCT order_id, seller_profile_id, ? FROM order_items WHERE order_id = ?", initial,
                    order);
        }
        return order;
    }

    private boolean hasTable(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"
                + " AND table_name = ?", Integer.class, table) == 1;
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

    private String status(long order) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order);
    }

    private List<String> fulfillments(long order) {
        if (!hasTable("order_fulfillments")) {
            return List.of();
        }
        return jdbc.queryForList("SELECT CONCAT(seller_profile_id, ' ', status) FROM order_fulfillments"
                + " WHERE order_id = ? ORDER BY seller_profile_id", String.class, order);
    }

    private List<String> events(String topic) {
        return jdbc.queryForList("SELECT payload FROM outbox_events WHERE topic = ? ORDER BY id", String.class, topic);
    }

    private interface Checks {
        void run() throws Exception;
    }

    private void refusingEvents(String topic, Checks checks) throws Exception {
        jdbc.execute("ALTER TABLE outbox_events ADD CONSTRAINT refuse_topic CHECK (topic <> '" + topic + "')");
        try {
            checks.run();
        } finally {
            jdbc.execute("ALTER TABLE outbox_events DROP CHECK refuse_topic");
        }
    }

    private long productId(long order, String name) {
        return jdbc.queryForObject("SELECT product_id FROM order_items WHERE order_id = ? AND product_name = ?",
                Long.class, order, name);
    }

    /** The seller's view of the address that {@code order()} writes. */
    private String address() throws Exception {
        return JSON.writeValueAsString(jdbc.queryForMap("SELECT recipient_name AS recipientName, street, city, state,"
                + " postal_code AS postalCode, country, phone FROM shipping_addresses ORDER BY id DESC LIMIT 1"));
    }

    private static String payload(long order) {
        return "{\"orderId\":" + order + ",\"buyerId\":" + BUYER + "}";
    }

    private JsonNode read(long order, long seller) throws Exception {
        return query("{ sellerFulfillment(id: " + order + ") " + SELLER_FIELDS, 1000 + seller,
                "SELLER");
    }

    private JsonNode ship(long order, long seller) throws Exception {
        return query("mutation { markOrderShipped(id: " + order + ") { id status } }", 1000 + seller, "SELLER");
    }

    private JsonNode deliver(long order, long seller) throws Exception {
        return query("mutation { markOrderDelivered(id: " + order + ") { id status } }", 1000 + seller, "SELLER");
    }

    private JsonNode cancel(long order, long user, String role) throws Exception {
        return query("mutation { cancelOrder(id: " + order + ") { id status } }", user, role);
    }

    private JsonNode bySeller(long seller) throws Exception {
        InternalAuthProperties caller = new InternalAuthProperties();
        caller.setServiceName("seller-service");
        caller.setSigningKey("test-only-synthetic-internal-key-seller-service-0123456789abcdef");
        HttpResponse<String> response = http.send(HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/orders/by-seller/" + seller))
                .header(InternalServiceAuthenticationFilter.HEADER,
                        "Bearer " + new InternalServiceTokens(caller, JWT).issue("order-service"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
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
            server.createContext("/internal/sellers/me", exchange -> {
                String token = exchange.getRequestHeaders().getFirst("Authorization").substring(7);
                long user = JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1])).get("userId")
                        .asLong();
                long seller = user - 1000;
                answer(exchange, "{\"id\":" + seller + ",\"userId\":" + user + ",\"storeName\":\"s\",\"active\":"
                        + !CLOSED.contains(seller) + "}");
            });
            server.createContext("/internal/users/", exchange -> {
                BUYER_LOOKUPS.incrementAndGet();
                answer(exchange, "{\"id\":" + BUYER + ",\"email\":\"buyer@example.test\",\"firstName\":\"Bea\","
                        + "\"lastName\":\"Buyer\",\"roles\":[\"BUYER\"],\"createdAt\":\"2026-01-01T00:00:00\"}");
            });
            server.createContext("/internal/carts/me", exchange -> answer(exchange, "{\"items\":["
                    + cartLine(1, A) + "," + cartLine(2, B) + "," + cartLine(3, A) + "],\"total\":30.00}"));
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

    private static String cartLine(long product, long seller) {
        return "{\"productId\":" + product + ",\"productName\":\"p\",\"quantity\":1,\"unitPrice\":10.00,"
                + "\"sellerProfileId\":" + seller + ",\"cartItemId\":" + product + ",\"revision\":0}";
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
