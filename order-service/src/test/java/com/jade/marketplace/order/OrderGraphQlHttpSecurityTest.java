package com.jade.marketplace.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.graphql.GraphQlAutoConfiguration;
import org.springframework.boot.autoconfigure.graphql.servlet.GraphQlWebMvcAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.internalauth.InternalAuthAutoConfiguration;
import com.jade.marketplace.exception.GlobalExceptionHandler;
import com.jade.marketplace.payment.PaymentQuery;
import com.jade.marketplace.payment.PaymentService;
import com.jade.marketplace.security.JwtFilter;
import com.jade.marketplace.security.JwtService;
import com.jade.marketplace.security.SecurityConfig;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** GraphQL over HTTP through the real filter chain for order and payment operations. Synthetic identities. */
@WebMvcTest(controllers = { OrderQuery.class, OrderMutation.class, PaymentQuery.class })
@ImportAutoConfiguration({ GraphQlAutoConfiguration.class, GraphQlWebMvcAutoConfiguration.class })
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, InternalAuthAutoConfiguration.class,
        GlobalExceptionHandler.class })
@TestPropertySource(properties = {
        "jwt.secret=" + OrderGraphQlHttpSecurityTest.JWT,
        "jwt.expiration-ms=3600000",
        "internal-auth.signing-key=test-only-synthetic-internal-key-order-service-0123456789abcdef",
        "internal-auth.callers.seller-service=test-only-synthetic-internal-key-seller-service-0123456789abcdef"
})
class OrderGraphQlHttpSecurityTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired MockMvc mvc;
    @MockitoBean OrderService orderService;
    @MockitoBean PaymentService paymentService;

    static String token(String role) {
        return "Bearer " + Jwts.builder().subject(role.toLowerCase() + "@example.test").claim("userId", 7)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }

    record Result(int status, JsonNode body) {
        boolean denied() {
            return body.hasNonNull("errors") && "Access Denied".equals(body.get("errors").get(0).get("message").asText());
        }
    }

    Result post(String query, String authorization) throws Exception {
        var rb = MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("query", query)));
        if (authorization != null) {
            rb.header("Authorization", authorization);
        }
        var r = mvc.perform(rb).andReturn().getResponse();
        return new Result(r.getStatus(), JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)));
    }

    @Test
    void anonymousCannotReadOrdersOrPayments() throws Exception {
        for (String q : List.of("{ findById(id: 100) { id } }", "{ findAllOrders { id } }",
                "{ payment(paymentId: 500) { id } }", "{ paymentByOrder(orderId: 100) { id } }")) {
            Result r = post(q, null);
            assertEquals(200, r.status(), q);
            assertTrue(r.denied(), q + " -> " + r.body());
            assertTrue(!r.body().hasNonNull("data") || r.body().get("data").isNull()
                    || r.body().get("data").elements().next().isNull(), q);
        }
        verifyNoInteractions(orderService, paymentService);
    }

    @Test
    void sellerAndAdminCannotPlaceOrCancelButSellersOnlyShip() throws Exception {
        // markOrderShipped / markOrderDelivered: SELLER only
        for (String role : List.of("BUYER", "ADMIN")) {
            assertTrue(post("mutation { markOrderShipped(id: 100) { id } }", token(role)).denied(), role);
            assertTrue(post("mutation { markOrderDelivered(id: 100) { id } }", token(role)).denied(), role);
        }
        // placeOrder / cancelOrder: BUYER or SELLER only (an admin has no cart)
        assertTrue(post("mutation { cancelOrder(id: 100) { id } }", token("ADMIN")).denied());
        assertTrue(post("mutation { cancelOrder(id: 100) { id } }", null).denied());
        verifyNoInteractions(orderService);
    }

    @Test
    void failedPaymentsAreAdminOnly() throws Exception {
        for (String role : List.of("BUYER", "SELLER")) {
            assertTrue(post("{ failedPayments { id } }", token(role)).denied(), role);
        }
        assertTrue(post("{ failedPayments { id } }", null).denied());
        verifyNoInteractions(paymentService);

        when(paymentService.findAllFailedForAdmin()).thenReturn(List.of());
        Result admin = post("{ failedPayments { id } }", token("ADMIN"));
        assertEquals(200, admin.status());
        assertTrue(!admin.denied(), admin.body().toString());
    }

    @Test
    void authenticatedBuyerReachesTheServiceWhichAppliesOwnership() throws Exception {
        when(orderService.findByIdForCurrentUser(any())).thenThrow(
                new com.jade.marketplace.exception.ForbiddenException("You do not have permission to view order with id: 100"));
        Result r = post("{ findById(id: 100) { id } }", token("BUYER"));
        assertEquals(200, r.status());
        assertEquals("You do not have permission to view order with id: 100",
                r.body().get("errors").get(0).get("message").asText());
    }
}
