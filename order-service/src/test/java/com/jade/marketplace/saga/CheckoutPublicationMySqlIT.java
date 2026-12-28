package com.jade.marketplace.saga;

import static com.jade.marketplace.saga.SagaHarness.jdbc;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.jade.marketplace.order.OrderService;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shipping.PlaceOrderRequest;
import com.jade.marketplace.user.Role;

/** An order that never commits must leave no trace outside order-service: no event, no cart mutation. */
class CheckoutPublicationMySqlIT {

    private static SagaHarness h;

    @BeforeAll
    static void start() {
        h = SagaHarness.start();
        h.stopListeners();
    }

    @AfterAll
    static void stop() {
        if (h != null) {
            h.close();
        }
    }

    @Test
    void rolledBackOrderPublishesNothingAndLeavesTheCartAlone() {
        long product = SagaHarness.nextId();
        jdbc(h.inventory).update("INSERT INTO inventory (product_id, available_quantity, reserved_quantity, updated_at)"
                + " VALUES (?, 5, 0, NOW())", product);
        h.cartJson = "{\"items\":[{\"productId\":" + product + ",\"productName\":\"Synthetic\",\"quantity\":1,"
                + "\"unitPrice\":10.00,\"sellerProfileId\":1}],\"total\":10.00}";
        long buyer = SagaHarness.nextId();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(buyer, "buyer@example.test", List.of(Role.BUYER)), null, List.of()));
        try {
            new TransactionTemplate(h.order.getBean(PlatformTransactionManager.class)).executeWithoutResult(tx -> {
                h.order.getBean(OrderService.class)
                        .placeOrder(new PlaceOrderRequest("R", "S", "C", "ST", "0", "X", "0", false), "rollback-1");
                tx.setRollbackOnly();
            });
        } finally {
            SecurityContextHolder.clearContext();
        }

        assertThat(jdbc(h.order).queryForObject("SELECT COUNT(*) FROM orders WHERE buyer_id = ?", Integer.class, buyer))
                .isZero();
        assertThat(recordsOn(KafkaTopics.ORDER_PLACED, Duration.ofSeconds(6)))
                .noneMatch(value -> value.contains("\"buyerId\":" + buyer));
        assertThat(h.cartCalls()).noneMatch(call -> call.startsWith("DELETE"));
        assertThat(jdbc(h.order).queryForObject("SELECT COUNT(*) FROM checkout_requests WHERE buyer_id = ?",
                Integer.class, buyer)).as("the key is free again").isZero();
    }

    private static List<String> recordsOn(String topic, Duration window) {
        Map<String, Object> props = Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, h.brokers(),
                ConsumerConfig.GROUP_ID_CONFIG, "observer-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        List<String> values = new java.util.ArrayList<>();
        try (var consumer = new KafkaConsumer<>(props, new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of(topic));
            long end = System.nanoTime() + window.toNanos();
            while (System.nanoTime() < end) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> values.add(r.value()));
            }
        }
        return values;
    }
}
