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
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jade.marketplace.order.OrderService;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shipping.PlaceOrderRequest;
import com.jade.marketplace.user.Role;

/**
 * The whole saga with live listeners and relays. To fix what a saga step will find, the listeners of the downstream
 * services are stopped while the order is placed (and cancelled), then started again.
 */
class CheckoutSagaMySqlIT {

    private static final Duration BOUND = Duration.ofSeconds(60);
    private static SagaHarness h;

    @BeforeAll
    static void start() {
        h = SagaHarness.start("--payment.simulator.decline-above=500");
    }

    @AfterAll
    static void stop() {
        if (h != null) {
            h.close();
        }
    }

    private record Placed(long orderId, long productId, long buyerId) {
    }

    private static long product(int stock) {
        long id = SagaHarness.nextId();
        jdbc(h.inventory).update("INSERT INTO inventory (product_id, available_quantity, reserved_quantity, updated_at)"
                + " VALUES (?, ?, 0, NOW())", id, stock);
        return id;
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

    private static Placed place(long productId, int quantity, String unitPrice) {
        String total = new java.math.BigDecimal(unitPrice).multiply(java.math.BigDecimal.valueOf(quantity)).toString();
        h.cartJson = "{\"items\":[{\"productId\":" + productId + ",\"productName\":\"Synthetic\",\"quantity\":" + quantity
                + ",\"unitPrice\":" + unitPrice + ",\"sellerProfileId\":1}],\"total\":" + total + "}";
        long buyer = SagaHarness.nextId();
        long order = asBuyer(buyer, () -> h.order.getBean(OrderService.class)
                .placeOrder(new PlaceOrderRequest("R", "S", "C", "ST", "0", "X", "0", false), "saga-" + buyer).getId());
        return new Placed(order, productId, buyer);
    }

    private static void cancel(Placed placed) {
        asBuyer(placed.buyerId(), () -> h.order.getBean(OrderService.class).cancelOrder(placed.orderId()));
    }

    private static void downstream(boolean running) {
        for (var context : List.of(h.inventory, h.payment)) {
            var registry = context.getBean(KafkaListenerEndpointRegistry.class);
            if (running) {
                registry.start();
            } else {
                registry.stop();
            }
        }
    }

    private static String status(Placed p) {
        return jdbc(h.order).queryForObject("SELECT status FROM orders WHERE id = ?", String.class, p.orderId());
    }

    private static String stock(Placed p) {
        return jdbc(h.inventory).queryForObject(
                "SELECT CONCAT(available_quantity, '/', reserved_quantity) FROM inventory WHERE product_id = ?",
                String.class, p.productId());
    }

    private static List<String> payments(Placed p) {
        return jdbc(h.payment).queryForList("SELECT status FROM payments WHERE order_id = ?", String.class, p.orderId());
    }

    private static List<String> reservations(Placed p) {
        return jdbc(h.inventory).queryForList("SELECT status FROM order_reservations WHERE order_id = ?",
                String.class, p.orderId());
    }

    /** Every listener has consumed everything published so far: all outboxes drained and no lag. */
    private static void awaitQuiet() {
        for (var context : List.of(h.order, h.inventory, h.payment)) {
            await().atMost(BOUND).untilAsserted(() -> assertThat(jdbc(context)
                    .queryForObject("SELECT COUNT(*) FROM outbox_events WHERE status <> 'PUBLISHED'", Integer.class))
                    .isZero());
        }
    }

    private static int markers(org.springframework.context.ConfigurableApplicationContext context, String group,
            String topic, Placed p) {
        return jdbc(context).queryForObject(
                "SELECT COUNT(*) FROM processed_kafka_events WHERE consumer_group = ? AND event_key = ?", Integer.class,
                group, topic + ":" + p.orderId());
    }

    @Test
    void successfulCheckoutIsConfirmedWithOneChargeAndStockTaken() {
        Placed p = place(product(5), 2, "10.00");
        await().atMost(BOUND).until(() -> "CONFIRMED".equals(status(p)) && "3/0".equals(stock(p)));
        assertThat(payments(p)).containsExactly("COMPLETED");
        assertThat(reservations(p)).containsExactly("CONFIRMED");
        awaitQuiet();
    }

    @Test
    void insufficientStockCancelsWithoutACharge() {
        downstream(false);
        Placed p = place(product(5), 2, "10.00");
        jdbc(h.inventory).update("UPDATE inventory SET available_quantity = 1 WHERE product_id = ?", p.productId());
        downstream(true);
        await().atMost(BOUND).until(() -> "CANCELLED".equals(status(p)));
        awaitQuiet();
        assertThat(payments(p)).isEmpty();
        assertThat(reservations(p)).isEmpty();
        assertThat(stock(p)).isEqualTo("1/0");
    }

    @Test
    void missingInventoryRecordCancelsInsteadOfStayingPending() {
        downstream(false);
        Placed p = place(product(5), 1, "10.00");
        jdbc(h.inventory).update("DELETE FROM inventory WHERE product_id = ?", p.productId());
        downstream(true);
        await().atMost(BOUND).until(() -> "CANCELLED".equals(status(p)));
        awaitQuiet();
        assertThat(payments(p)).isEmpty();
    }

    @Test
    void declinedPaymentCancelsAndReleasesStockOnce() {
        Placed p = place(product(5), 2, "400.00");
        await().atMost(BOUND).until(() -> "CANCELLED".equals(status(p)) && "5/0".equals(stock(p)));
        awaitQuiet();
        assertThat(payments(p)).containsExactly("FAILED");
        assertThat(reservations(p)).containsExactly("RELEASED");
    }

    @Test
    void cancellationBeforeAnyDownstreamStepEndsWithoutChargeOrReservation() {
        downstream(false);
        Placed p = place(product(5), 2, "10.00");
        cancel(p);
        awaitQuiet();
        downstream(true);
        // both order events are consumed by inventory, in whichever order the two topics deliver them
        await().atMost(BOUND).until(() -> markers(h.inventory, "inventory-service-order-placed", "order-placed", p) == 1
                && markers(h.inventory, "inventory-service-order-cancelled", "order-cancelled", p) == 1
                && markers(h.payment, "payment-service-order-cancelled", "order-cancelled", p) == 1);
        await().atMost(BOUND).until(() -> "5/0".equals(stock(p)));
        awaitQuiet();
        assertThat(status(p)).isEqualTo("CANCELLED");
        assertThat(payments(p)).doesNotContain("COMPLETED");
        assertThat(reservations(p)).doesNotContain("RESERVED", "CONFIRMED");
    }

    @Test
    void cancellationAfterConfirmationRefundsAndRestocksOnce() {
        Placed p = place(product(5), 2, "10.00");
        await().atMost(BOUND).until(() -> "CONFIRMED".equals(status(p)) && "3/0".equals(stock(p)));
        cancel(p);
        await().atMost(BOUND).until(() -> List.of("REFUNDED").equals(payments(p)) && "5/0".equals(stock(p)));
        awaitQuiet();
        assertThat(status(p)).isEqualTo("CANCELLED");
        assertThat(reservations(p)).containsExactly("RELEASED");
    }
}
