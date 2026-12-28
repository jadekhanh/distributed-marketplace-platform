package com.jade.marketplace.saga;

import static com.jade.marketplace.saga.SagaHarness.jdbc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderService;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shipping.PlaceOrderRequest;
import com.jade.marketplace.user.Role;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.jade.marketplace.order.OrderStatus;
import com.jade.marketplace.order.OrderStatusConsumer;
import com.jade.marketplace.order.StuckOrderMonitor;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;

/** Orders that stop making progress are reported, never changed, and can be driven on by replaying the event. */
class StuckOrderRecoveryMySqlIT {

    private static SagaHarness h;

    @AfterAll
    static void stop() {
        if (h != null) {
            h.close();
        }
    }

    private static <T> T asBuyer(long buyer, Supplier<T> action) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(buyer, "buyer@example.test", List.of(Role.BUYER)), null, List.of()));
        try {
            return action.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static PlaceOrderRequest address(String street) {
        return new PlaceOrderRequest("R", street, "C", "ST", "0", "X", "0", true);
    }

    private static Order place(long buyer, String key, String street) {
        return asBuyer(buyer, () -> h.order.getBean(OrderService.class).placeOrder(address(street), key));
    }

    /** Stocks a new product and makes it the content of the cart. */
    private static long cartWithStockedProduct() {
        long product = SagaHarness.nextId();
        jdbc(h.inventory).update("INSERT INTO inventory (product_id, available_quantity, reserved_quantity, updated_at)"
                + " VALUES (?, 50, 0, NOW())", product);
        h.cartJson = "{\"items\":[{\"productId\":" + product + ",\"productName\":\"Synthetic\",\"quantity\":1,"
                + "\"unitPrice\":10.00,\"sellerProfileId\":1,\"cartItemId\":77,\"revision\":3}],\"total\":10.00}";
        return product;
    }

    private static int count(String table, String where, Object... args) {
        return jdbc(h.order).queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + where, Integer.class, args);
    }

    @BeforeAll
    static void start() {
        h = SagaHarness.start();
    }

    private static List<Long> stuck() {
        return h.order.getBean(StuckOrderMonitor.class).findStuck().stream().map(Order::getId).toList();
    }

    private static String status(long order) {
        return jdbc(h.order).queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order);
    }

    private static void age(long order) {
        jdbc(h.order).update("UPDATE orders SET created_at = created_at - INTERVAL 1 DAY WHERE id = ?", order);
    }

    @Test
    void lostEvent_isReportedAndNotActedOn_thenReplayCompletesTheOrderExactlyOnceInEffect() {
        long product = cartWithStockedProduct();
        long buyer = SagaHarness.nextId();
        // the event counts as published but no consumer ever acts on it, as after dead-lettering
        long order = new TransactionTemplate(h.order.getBean(PlatformTransactionManager.class)).execute(tx -> {
            long id = place(buyer, "stuck-order-1", "S").getId();
            jdbc(h.order).update("UPDATE outbox_events SET status = 'PUBLISHED' WHERE dedup_key = ?",
                    "order-placed:" + id);
            return id;
        });
        assertThat(stuck()).doesNotContain(order); // young
        age(order);

        h.order.getBean(StuckOrderMonitor.class).report();
        assertThat(stuck()).contains(order);
        assertThat(status(order)).isEqualTo("PENDING");

        // the statement documented in the README
        String replay = "UPDATE outbox_events SET status = 'PENDING', attempts = 0, next_attempt_at = UTC_TIMESTAMP(6),"
                + " claimed_by = NULL, claimed_until = NULL WHERE dedup_key = ?";
        jdbc(h.order).update(replay, "order-placed:" + order);
        await().atMost(Duration.ofSeconds(60)).until(() -> status(order).equals("CONFIRMED"));
        jdbc(h.order).update(replay, "order-placed:" + order);
        await().atMost(Duration.ofSeconds(30)).until(() -> count("outbox_events",
                "dedup_key = ? AND status = 'PUBLISHED'", "order-placed:" + order) == 1);
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10)).until(() -> jdbc(h.inventory)
                .queryForObject("SELECT CONCAT(available_quantity, '/', reserved_quantity) FROM inventory"
                        + " WHERE product_id = ?", String.class, product).equals("49/0"));
        assertThat(jdbc(h.payment).queryForObject("SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class,
                order)).isEqualTo(1);
        assertThat(stuck()).doesNotContain(order);
    }

    @Test
    void aDelayedPaymentResultStillCompletesAStuckOrder() {
        long order = SagaHarness.nextId();
        jdbc(h.order).update("INSERT INTO orders (id, buyer_id, status, total_amount, created_at)"
                + " VALUES (?, 1, 'PROCESSING', 10.00, NOW())", order);
        age(order);
        assertThat(stuck()).contains(order);

        h.order.getBean(OrderStatusConsumer.class)
                .handlePaymentProcessed(new PaymentProcessedEvent(order, order, 1L, java.math.BigDecimal.TEN));

        assertThat(status(order)).isEqualTo(OrderStatus.CONFIRMED.name());
        assertThat(stuck()).doesNotContain(order);
    }
}
