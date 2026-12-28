package com.jade.marketplace.integration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.DirtiesContext.ClassMode;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import com.jade.internalauth.InternalServiceTokens;
import com.jade.marketplace.client.InventoryServiceClient;
import com.jade.marketplace.client.PaymentServiceClient;
import com.jade.marketplace.security.JwtService;

/**
 * Real HTTP between order-service's real clients and the real inventory-service and payment-service
 * (started in-process, each with its own isolated H2 database and its own Spring Security chain).
 * Shows that legitimate service-to-service calls succeed and that the same endpoints refuse
 * everything else. All identities and keys are synthetic.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@EmbeddedKafka(partitions = 1)
@IsolatedOrderTest(properties = "spring.datasource.url=jdbc:h2:mem:s2s_order_it")
@DirtiesContext(classMode = ClassMode.AFTER_CLASS)
public class ServiceToServiceHttpIntegrationTest {

    private static DistributedServicesTestLauncher services;

    @Autowired InternalServiceTokens orderTokens; // order-service's own, real token issuer
    @Autowired JwtService jwtService;

    @BeforeAll
    static void start(@Autowired Environment environment) {
        services = DistributedServicesTestLauncher.start(environment);
    }

    @AfterAll
    static void stop() {
        if (services != null) {
            services.close();
            services = null;
        }
    }

    private static String key(String service) {
        return "test-only-synthetic-internal-key-" + service + "-0123456789abcdef";
    }

    private static InternalServiceTokens tokensOf(String service, String keyOwner) {
        InternalAuthProperties p = new InternalAuthProperties();
        p.setServiceName(service);
        p.setSigningKey(key(keyOwner));
        return new InternalServiceTokens(p, "unrelated-synthetic-user-jwt-secret-0123456789");
    }

    private static int statusOf(WebClientResponseException ex) {
        return ex.getStatusCode().value();
    }

    // ---- legitimate calls, through the real clients ----

    @Test
    void orderServiceClientValidatesStockInInventoryService() {
        InventoryServiceClient client = new InventoryServiceClient(WebClient.builder(), orderTokens,
                services.inventoryBaseUrl());
        assertDoesNotThrow(() -> client.validateAvailableStock(1L, 5)); // seeded stock is 10
    }

    @Test
    void inventoryStillRefusesInsufficientStockForAnAuthenticatedService() {
        InventoryServiceClient client = new InventoryServiceClient(WebClient.builder(), orderTokens,
                services.inventoryBaseUrl());
        WebClientResponseException ex = assertThrows(WebClientResponseException.class,
                () -> client.validateAvailableStock(1L, 500));
        // a business rejection, not an authentication or authorization failure
        assertNotEquals(401, statusOf(ex));
        assertNotEquals(403, statusOf(ex));
    }

    @Test
    void orderServiceClientReachesPaymentServiceAndGetsABusinessAnswer() {
        PaymentServiceClient client = new PaymentServiceClient(WebClient.builder(), orderTokens,
                services.paymentBaseUrl());
        WebClientResponseException ex = assertThrows(WebClientResponseException.class,
                () -> client.getPaymentByOrderId(424242L));
        assertEquals(404, statusOf(ex)); // authorised; there simply is no such payment
    }

    @Test
    void catalogServiceMayCreateInventoryButOrderServiceMayNot() {
        WebClient catalog = WebClient.builder().baseUrl(services.inventoryBaseUrl())
                .defaultHeader(InternalServiceAuthenticationFilter.HEADER,
                        "Bearer " + tokensOf("catalog-service", "catalog-service").issue("inventory-service"))
                .build();
        var created = catalog.post().uri("/internal/inventory").bodyValue(Map.of("productId", 77, "quantity", 3))
                .retrieve().toBodilessEntity().block();
        assertEquals(201, created.getStatusCode().value());

        WebClient order = WebClient.builder().baseUrl(services.inventoryBaseUrl())
                .defaultHeader(InternalServiceAuthenticationFilter.HEADER,
                        "Bearer " + orderTokens.issue("inventory-service"))
                .build();
        WebClientResponseException ex = assertThrows(WebClientResponseException.class,
                () -> order.post().uri("/internal/inventory").bodyValue(Map.of("productId", 78, "quantity", 3))
                        .retrieve().toBodilessEntity().block());
        assertEquals(403, statusOf(ex));
    }

    // ---- everything else is refused ----

    @Test
    void anEndUserTokenAloneCannotCallInternalEndpoints() {
        String buyer = "Bearer " + jwtService.generateToken("buyer@example.test", 42L,
                List.of(new SimpleGrantedAuthority("ROLE_BUYER"), new SimpleGrantedAuthority("ROLE_ADMIN")));
        WebClient web = WebClient.builder().baseUrl(services.inventoryBaseUrl()).build();
        WebClientResponseException ex = assertThrows(WebClientResponseException.class,
                () -> web.post().uri("/internal/inventory").header("Authorization", buyer)
                        .bodyValue(Map.of("productId", 79, "quantity", 999999)).retrieve().toBodilessEntity().block());
        assertEquals(403, statusOf(ex));

        WebClient payments = WebClient.builder().baseUrl(services.paymentBaseUrl()).build();
        ex = assertThrows(WebClientResponseException.class, () -> payments.get()
                .uri("/internal/payments/by-order/1").header("Authorization", buyer).retrieve().toBodilessEntity().block());
        assertEquals(403, statusOf(ex));
    }

    @Test
    void aClientWithoutAnyCredentialsIsUnauthorised() {
        WebClient web = WebClient.builder().baseUrl(services.inventoryBaseUrl()).build();
        WebClientResponseException ex = assertThrows(WebClientResponseException.class, () -> web.post()
                .uri("/internal/inventory/validate").bodyValue(Map.of("productId", 1, "quantity", 1)).retrieve()
                .toBodilessEntity().block());
        assertEquals(401, statusOf(ex));
    }

    @Test
    void aClientSigningWithTheWrongKeyIsUnauthorised() {
        InventoryServiceClient impostor = new InventoryServiceClient(WebClient.builder(),
                tokensOf("order-service", "attacker"), services.inventoryBaseUrl());
        WebClientResponseException ex = assertThrows(WebClientResponseException.class,
                () -> impostor.validateAvailableStock(1L, 1));
        assertEquals(401, statusOf(ex));
    }
}
