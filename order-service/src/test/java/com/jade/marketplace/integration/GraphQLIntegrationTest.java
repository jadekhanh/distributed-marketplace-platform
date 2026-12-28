package com.jade.marketplace.integration;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.tester.AutoConfigureGraphQlTester;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.graphql.test.tester.HttpGraphQlTester;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.DirtiesContext.ClassMode;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderRepository;
import com.jade.marketplace.order.OrderStatus;
import com.jade.marketplace.security.JwtService;

/**
 * Integration test for GraphQL order queries with JWT authentication
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // this test does not use Kafka: no Kafka client (producer, consumer, admin) is created at all
        "spring.autoconfigure.exclude=" + IsolatedTestEnvironmentGuard.KAFKA_AUTOCONFIG })
@DirtiesContext(classMode = ClassMode.AFTER_CLASS)
@AutoConfigureGraphQlTester
@IsolatedOrderTest(properties = "spring.datasource.url=jdbc:h2:mem:graphql_it")
public class GraphQLIntegrationTest {

    // KafkaAutoConfiguration is excluded, so the application's own Kafka beans get inert mocks:
    // no listener container, producer, consumer or admin client can exist in this context
    @MockitoBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @MockitoBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @MockitoBean
    private ConsumerFactory<String, Object> consumerFactory;

    // sends GraphQL requests to order-service during the test
    @Autowired
    private HttpGraphQlTester graphQlTester;

    @Autowired
    private OrderRepository orderRepository;

    // creates a JWT so the test can act as a logged-in buyer
    @Autowired
    private JwtService jwtService;

    /**
     * Clears orders before each test for a clean slate
     */
    @BeforeEach
    void cleanDatabase() {
        // remove all rows from the orders table
        orderRepository.deleteAll();
    }

    @Test
    void findAllOrders_shouldReturnBuyerOrders() {
        // buyer id
        Long buyerId = 99L;

        // create an order belonging to this buyer
        Order order = new Order(buyerId, new BigDecimal("19.99"));

        // set order to a non-default status for assertion
        order.setStatus(OrderStatus.CONFIRMED);
        orderRepository.save(order);

        // build a JWT matching the buyer who owns the order
        String token = jwtService.generateToken(
                "buyer@plushies.com", // email claim in the token
                buyerId, // user id claim in the token
                List.of(new SimpleGrantedAuthority("ROLE_BUYER"))); // buyer role for @PreAuthorize

        // attach the JWT as Bearer auth on GraphQL requests
        HttpGraphQlTester authenticated = graphQlTester.mutate()
                .headers(headers -> headers.setBearerAuth(token)) // add Authorization: Bearer ...
                .build(); // return a new tester with auth headers

        // GraphQL query to fetch all orders for the current buyer
        String query = """
                query {
                    findAllOrders {
                        id
                        status
                        totalAmount
                    }
                }
                """;

        // run the GraphQL query against order-service
        var response = authenticated.document(query).execute();

        // assert the first returned order has status CONFIRMED
        response.path("findAllOrders[0].status").entity(String.class).isEqualTo("CONFIRMED");
    }
}
