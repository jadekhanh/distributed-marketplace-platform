package com.jade.marketplace.saga;

import static com.jade.marketplace.saga.SagaHarness.jdbc;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jade.inventoryservice.inventory.InventoryManagementService;
import com.jade.inventoryservice.kafka.InventoryConsumer;
import com.jade.marketplace.order.OrderService;
import com.jade.marketplace.order.OrderStatusConsumer;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;
import com.jade.marketplace.user.Role;
import com.jade.paymentservice.kafka.PaymentConsumer;

/**
 * Business invariants of checkout under duplicate, reordered and concurrent delivery, on real MySQL. Kafka listeners
 * are stopped: each test calls the consumer handlers itself (the same transactional entry points a delivery uses),
 * so interleavings are chosen by the test, with barriers where two deliveries must overlap.
 */
class CheckoutCorrectnessMySqlIT {

    private static final BigDecimal TOTAL = new BigDecimal("20.00");
    private static SagaHarness h;
    private static InventoryConsumer inventory;
    private static PaymentConsumer payment;
    private static OrderStatusConsumer orders;

    @BeforeAll
    static void start() {
        h = SagaHarness.start();
        h.stopListeners();
        inventory = h.inventory.getBean(InventoryConsumer.class);
        payment = h.payment.getBean(PaymentConsumer.class);
        orders = h.order.getBean(OrderStatusConsumer.class);
    }

    @AfterAll
    static void stop() {
        if (h != null) {
            h.close();
        }
    }

    // ---------------------------------------------------------------- helpers

    private static long product(int stock) {
        long id = SagaHarness.nextId();
        jdbc(h.inventory).update("INSERT INTO inventory (product_id, available_quantity, reserved_quantity, updated_at)"
                + " VALUES (?, ?, 0, NOW())", id, stock);
        return id;
    }

    private static long order(String status) {
        long id = SagaHarness.nextId();
        jdbc(h.order).update("INSERT INTO orders (id, buyer_id, status, total_amount, created_at)"
                + " VALUES (?, 1, ?, ?, NOW())", id, status, TOTAL);
        return id;
    }

    private static OrderPlacedEvent placed(long orderId, long productId, int quantity) {
        return new OrderPlacedEvent(orderId, 1L, TOTAL, List.of(new OrderLineItemEvent(productId, quantity)));
    }

    private static InventoryReservedEvent reserved(long orderId) {
        return new InventoryReservedEvent(orderId, 1L, TOTAL);
    }

    private static PaymentProcessedEvent paid(long orderId) {
        return new PaymentProcessedEvent(1L, orderId, 1L, TOTAL);
    }

    private static OrderCancelledEvent cancelled(long orderId) {
        return new OrderCancelledEvent(orderId, 1L, "test");
    }

    /** "available/reserved" */
    private static String stock(long productId) {
        return jdbc(h.inventory).queryForObject(
                "SELECT CONCAT(available_quantity, '/', reserved_quantity) FROM inventory WHERE product_id = ?",
                String.class, productId);
    }

    private static List<String> reservations(long orderId) {
        return jdbc(h.inventory).queryForList("SELECT status FROM order_reservations WHERE order_id = ?",
                String.class, orderId);
    }

    private static List<String> payments(long orderId) {
        return jdbc(h.payment).queryForList("SELECT status FROM payments WHERE order_id = ?", String.class, orderId);
    }

    private static String status(long orderId) {
        return jdbc(h.order).queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    /** Releases all actions at the same instant and returns what each one threw (null = succeeded). */
    private static List<Throwable> race(Runnable... actions) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(actions.length);
        try {
            CyclicBarrier barrier = new CyclicBarrier(actions.length);
            List<Future<?>> futures = new ArrayList<>();
            for (Runnable action : actions) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    action.run();
                    return null;
                }));
            }
            List<Throwable> failures = new ArrayList<>();
            for (Future<?> f : futures) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                    failures.add(null);
                } catch (java.util.concurrent.ExecutionException e) {
                    failures.add(e.getCause());
                }
            }
            return failures;
        } finally {
            pool.shutdownNow();
        }
    }

    /** What Kafka does with a failed delivery: hand the same record to the handler again. */
    private static void redeliver(Runnable action, Throwable failure) {
        if (failure != null) {
            action.run();
        }
    }

    // ---------------------------------------------------------------- stock

    @Test
    void twoBuyersCompetingForTheLastUnit_exactlyOneReserves() throws Exception {
        for (int round = 0; round < 10; round++) {
            long product = product(1);
            long a = SagaHarness.nextId(), b = SagaHarness.nextId();
            List<Throwable> failures = race(() -> inventory.handleOrderPlaced(placed(a, product, 1)),
                    () -> inventory.handleOrderPlaced(placed(b, product, 1)));
            assertThat(failures).containsOnlyNulls();
            assertThat(stock(product)).isEqualTo("1/1");
            assertThat(reservations(a).size() + reservations(b).size()).isEqualTo(1);
        }
    }

    @Test
    void insufficientStockOnOneLine_reservesNothingAndDoesNotThrow() {
        long plenty = product(5), none = product(0);
        long order = SagaHarness.nextId();
        inventory.handleOrderPlaced(new OrderPlacedEvent(order, 1L, TOTAL,
                List.of(new OrderLineItemEvent(plenty, 2), new OrderLineItemEvent(none, 1))));
        assertThat(stock(plenty)).isEqualTo("5/0");
        assertThat(reservations(order)).doesNotContain("RESERVED");
    }

    @Test
    void missingInventoryRecord_isABusinessOutcomeNotAnError() {
        long order = SagaHarness.nextId();
        inventory.handleOrderPlaced(placed(order, SagaHarness.nextId(), 1));
        assertThat(reservations(order)).doesNotContain("RESERVED");
    }

    @Test
    void concurrentDuplicateReservationRequests_reserveOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            long product = product(10);
            long order = SagaHarness.nextId();
            Runnable delivery = () -> inventory.handleOrderPlaced(placed(order, product, 3));
            for (Throwable failure : race(delivery, delivery)) {
                redeliver(delivery, failure);
            }
            assertThat(stock(product)).isEqualTo("10/3");
            assertThat(reservations(order)).containsExactly("RESERVED");
        }
    }

    @Test
    void concurrentReleaseByPaymentFailureAndCancellation_releasesOnlyThisOrdersStock() throws Exception {
        for (int round = 0; round < 10; round++) {
            long product = product(10);
            long order = SagaHarness.nextId(), other = SagaHarness.nextId();
            inventory.handleOrderPlaced(placed(order, product, 3));
            inventory.handleOrderPlaced(placed(other, product, 4));
            Runnable failed = () -> inventory.handlePaymentFailed(new PaymentFailedEvent(order, 1L, "declined"));
            Runnable cancel = () -> inventory.handleOrderCancelled(cancelled(order));
            List<Throwable> failures = race(failed, cancel);
            redeliver(failed, failures.get(0));
            redeliver(cancel, failures.get(1));
            cancel.run(); // late duplicate
            assertThat(stock(product)).isEqualTo("10/4");
            assertThat(reservations(order)).containsExactly("RELEASED");
        }
    }

    @Test
    void cancellationBeforeTheReservationExists_leavesNoStockReserved() {
        long product = product(5);
        long order = SagaHarness.nextId();
        inventory.handleOrderCancelled(cancelled(order));
        inventory.handleOrderPlaced(placed(order, product, 2));
        assertThat(stock(product)).isEqualTo("5/0");
        assertThat(reservations(order)).doesNotContain("RESERVED");
    }

    @Test
    void cancellationAfterConfirmation_restocksExactlyOnce() {
        long product = product(5);
        long order = SagaHarness.nextId();
        inventory.handleOrderPlaced(placed(order, product, 2));
        inventory.handlePaymentProcessed(paid(order));
        assertThat(stock(product)).isEqualTo("3/0");
        inventory.handleOrderCancelled(cancelled(order));
        inventory.handleOrderCancelled(cancelled(order));
        assertThat(stock(product)).isEqualTo("5/0");
    }

    @Test
    void confirmationRacingCancellation_neverLosesOrInventsStock() throws Exception {
        for (int round = 0; round < 10; round++) {
            long product = product(5);
            long order = SagaHarness.nextId();
            inventory.handleOrderPlaced(placed(order, product, 2));
            Runnable confirm = () -> inventory.handlePaymentProcessed(paid(order));
            Runnable cancel = () -> inventory.handleOrderCancelled(cancelled(order));
            List<Throwable> failures = race(confirm, cancel);
            redeliver(confirm, failures.get(0));
            redeliver(cancel, failures.get(1));
            assertThat(stock(product)).isEqualTo("5/0");
        }
    }

    @Test
    void sellerStockUpdateRacingReservations_doesNotEraseAReservation() throws Exception {
        InventoryManagementService management = h.inventory.getBean(InventoryManagementService.class);
        for (int round = 0; round < 10; round++) {
            long product = product(10);
            long order = SagaHarness.nextId();
            Runnable reserve = () -> inventory.handleOrderPlaced(placed(order, product, 3));
            List<Throwable> failures = race(reserve, () -> management.updateAvailableQuantity(product, 20));
            redeliver(reserve, failures.get(0));
            assertThat(stock(product)).isEqualTo("20/3");
        }
    }

    // ---------------------------------------------------------------- payment

    @Test
    void duplicatePaymentTriggers_chargeOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            long order = SagaHarness.nextId();
            Runnable delivery = () -> payment.handleInventoryReserved(reserved(order));
            for (Throwable failure : race(delivery, delivery)) {
                redeliver(delivery, failure);
            }
            assertThat(payments(order)).containsExactly("COMPLETED");
        }
    }

    @Test
    void cancellationBeforePaymentIsCreated_meansNoCharge() {
        long order = SagaHarness.nextId();
        payment.handleOrderCancelled(cancelled(order));
        payment.handleInventoryReserved(reserved(order));
        assertThat(payments(order)).doesNotContain("COMPLETED");
    }

    @Test
    void paymentRacingCancellation_neverLeavesACompletedCharge() throws Exception {
        for (int round = 0; round < 15; round++) {
            long order = SagaHarness.nextId();
            Runnable charge = () -> payment.handleInventoryReserved(reserved(order));
            Runnable cancel = () -> payment.handleOrderCancelled(cancelled(order));
            List<Throwable> failures = race(charge, cancel);
            redeliver(charge, failures.get(0));
            redeliver(cancel, failures.get(1));
            assertThat(payments(order)).doesNotContain("COMPLETED");
        }
    }

    @Test
    void duplicateCancellation_refundsOnce() throws Exception {
        long order = SagaHarness.nextId();
        payment.handleInventoryReserved(reserved(order));
        Runnable cancel = () -> payment.handleOrderCancelled(cancelled(order));
        for (Throwable failure : race(cancel, cancel)) {
            redeliver(cancel, failure);
        }
        String first = jdbc(h.payment).queryForObject(
                "SELECT refund_transaction_id FROM payments WHERE order_id = ?", String.class, order);
        cancel.run();
        assertThat(payments(order)).containsExactly("REFUNDED");
        assertThat(jdbc(h.payment).queryForObject(
                "SELECT refund_transaction_id FROM payments WHERE order_id = ?", String.class, order)).isEqualTo(first);
    }

    // ---------------------------------------------------------------- order status

    @Test
    void paymentOutcomeArrivingBeforeReservationOutcome_stillConfirms() {
        long order = order("PENDING");
        orders.handlePaymentProcessed(paid(order));
        orders.handleInventoryReserved(reserved(order));
        assertThat(status(order)).isEqualTo("CONFIRMED");
    }

    @Test
    void stalePaymentFailure_doesNotOverwriteACompletedState() {
        for (String state : List.of("CONFIRMED", "SHIPPED", "DELIVERED")) {
            long order = order(state);
            orders.handlePaymentFailed(new PaymentFailedEvent(order, 1L, "stale"));
            assertThat(status(order)).isEqualTo(state);
        }
    }

    @Test
    void latePaymentSuccess_doesNotConfirmACancelledOrder() {
        long order = order("CANCELLED");
        orders.handlePaymentProcessed(paid(order));
        assertThat(status(order)).isEqualTo("CANCELLED");
    }

    @Test
    void buyerCancellationRacingPaymentSuccess_endsCancelled() throws Exception {
        OrderService service = h.order.getBean(OrderService.class);
        for (int round = 0; round < 15; round++) {
            long order = order("PROCESSING");
            Runnable cancel = () -> {
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                        new AuthenticatedUser(1L, "buyer@example.test", List.of(Role.BUYER)), null, List.of()));
                try {
                    service.cancelOrder(order);
                } finally {
                    SecurityContextHolder.clearContext();
                }
            };
            Runnable success = () -> orders.handlePaymentProcessed(paid(order));
            List<Throwable> failures = race(cancel, success);
            redeliver(success, failures.get(1));
            // the buyer's cancellation was accepted (CONFIRMED orders are cancellable), so it must win either way
            assertThat(failures.get(0)).isNull();
            assertThat(status(order)).isEqualTo("CANCELLED");
        }
    }
}
