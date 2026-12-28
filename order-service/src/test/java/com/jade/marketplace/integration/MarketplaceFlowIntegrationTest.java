package com.jade.marketplace.integration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.tester.AutoConfigureHttpGraphQlTester;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.graphql.test.tester.HttpGraphQlTester;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.DirtiesContext.ClassMode;
import org.springframework.lang.NonNull;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.jade.marketplace.client.CartDto;
import com.jade.marketplace.client.CartItemDto;
import com.jade.marketplace.client.CartServiceClient;
import com.jade.marketplace.client.InventoryServiceClient;
import com.jade.marketplace.client.NotificationServiceClient;
import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderRepository;
import com.jade.marketplace.order.OrderStatus;
import com.jade.marketplace.security.JwtService;

/**
 * End-to-end test for checkout: place order over GraphQL, then wait for Kafka
 * to confirm it
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureHttpGraphQlTester
@EmbeddedKafka(partitions = 1)
@IsolatedOrderTest(properties = "spring.datasource.url=jdbc:h2:mem:flow_order_it;MODE=MySQL")
@DirtiesContext(classMode = ClassMode.AFTER_CLASS)
public class MarketplaceFlowIntegrationTest {

    // owned by this test class: created in @BeforeAll, always closed in @AfterAll
    private static DistributedServicesTestLauncher distributedServices;

    // sends GraphQL requests to order-service during the test
    @Autowired
    private HttpGraphQlTester graphQlTester;

    @Autowired
    private OrderRepository orderRepository;

    // creates a JWT so the test can act as a logged-in buyer
    @Autowired
    private JwtService jwtService;

    // fake cart-service HTTP calls so the test does not need a real cart-service
    @MockitoBean
    private CartServiceClient cartServiceClient;

    // fake inventory HTTP calls during checkout validation
    @MockitoBean
    private InventoryServiceClient inventoryServiceClient;

    // fake notification HTTP calls after order events
    @MockitoBean
    private NotificationServiceClient notificationServiceClient;

    // start inventory-service and payment-service in-process before all tests run
    @BeforeAll
    static void startDistributedServices(@Autowired Environment environment) {
        distributedServices = DistributedServicesTestLauncher.start(environment);
    }

    // stop the in-process services after all tests finish
    @AfterAll
    static void stopDistributedServices() {
        if (distributedServices != null) {
            distributedServices.close();
            distributedServices = null;
        }
    }

    // clear orders table before each test for a clean checkout run
    @BeforeEach
    void cleanDatabase() {
        orderRepository.deleteAll();
    }

    // wait (bounded) until the order reaches the expected async status
    private Order waitForOrderStatus(@NonNull Long orderId, OrderStatus expectedStatus) {
        await().alias("order " + orderId + " to reach status " + expectedStatus)
                .atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> assertEquals(expectedStatus,
                        orderRepository.findById(orderId).orElseThrow().getStatus(),
                        "current status of order " + orderId));
        return orderRepository.findById(orderId).orElseThrow();
    }

    @Test
    void placeOrder_shouldConfirmAfterKafkaProcessing() {
        // test buyer id stored on the order
        Long buyerId = 42L;

        // create a valid buyer JWT for authenticated GraphQL calls
        String buyerToken = jwtService.generateToken(
                "jellycat@plushies.com",
                buyerId,
                List.of(new SimpleGrantedAuthority("ROLE_BUYER")));

        // build a fake shopping cart for the test
        // when placeOrder is callled, order-service calls cartServiceClient.getMyCart()
        // to get this cart
        CartDto cart = new CartDto(
                List.of(new CartItemDto(1L, "Squishy ice cream", 1, new BigDecimal("12.99"), 10L)),
                new BigDecimal("12.99"));

        // whe cartServiceClient.getMyCart() is called, return the fake cart above
        when(cartServiceClient.getMyCart()).thenReturn(cart);

        // after checkout, order-service calls cartServiceClient.clearMyCart() to clear
        // the cart
        doNothing().when(cartServiceClient).clearMyCart();

        // during placeOrder, order-service checks stock via inventory service
        // this stub skips real validation and always succeeds for any product id and
        // quantity
        doNothing().when(inventoryServiceClient).validateAvailableStock(anyLong(), anyInt());

        // order flow may notify the user via notification service, this stub skips
        // notification calls so notification-service isn't needed
        doNothing().when(notificationServiceClient).createNotificationForUser(anyLong(), anyString(), anyString());

        // build a GraphQL client that sends the buyer JWT on every request
        // this lets the test call placeOrder as a logged-in buyer like a real client
        // would
        HttpGraphQlTester buyerTester = graphQlTester.mutate()
                .headers(headers -> headers.setBearerAuth(buyerToken))
                .build();

        // GraphQL mutation that places an order from the mocked cart
        String placeOrderMutation = """
                mutation {
                    placeOrder(idempotencyKey: "marketplace-flow-1", request: {
                        recipientName: "Jelly Cat Tran",
                        street: "123 Plushie Lane",
                        city: "San Francisco",
                        state: "CA",
                        postalCode: "94105",
                        country: "USA",
                        phone: "555-0100",
                        saveAddress: false
                    }) {
                        id
                        status
                        totalAmount
                    }
                }
                """;

        // run placeOrder through GraphQL
        var placeOrderResponse = buyerTester.document(placeOrderMutation).execute();

        // read the created order id from the GraphQL response
        String orderId = placeOrderResponse.path("placeOrder.id").entity(String.class).get();

        // order should start as PENDING before Kafka workers finish
        placeOrderResponse.path("placeOrder.status").entity(String.class).isEqualTo("PENDING");

        // wait for inventory reserve + payment events to move order to CONFIRMED
        Order confirmedOrder = waitForOrderStatus(Objects.requireNonNull(Long.valueOf(orderId)), OrderStatus.CONFIRMED);

        // assert async checkout completed successfully
        assertEquals(OrderStatus.CONFIRMED, confirmedOrder.getStatus());
    }
}
