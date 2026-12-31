package com.jade.marketplace.saga;

import static com.jade.marketplace.saga.SagaHarness.jdbc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

/** One order per (buyer, idempotency key), on real MySQL 8.4. */
class CheckoutIdempotencyMySqlIT {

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
        h.stopListeners();
    }

    private static void slowCartReads(AtomicInteger reads) {
        h.onCartRead = () -> {
            reads.incrementAndGet();
            try {
                Thread.sleep(500); // keeps the first request open while the others arrive
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    @Test
    void concurrentRequestsWithOneKey_createOneOrderAndOneEvent() throws Exception {
        cartWithStockedProduct();
        long buyer = SagaHarness.nextId();
        AtomicInteger reads = new AtomicInteger();
        slowCartReads(reads);

        List<CompletableFuture<Long>> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> place(buyer, "concurrent-1", "S").getId()));
        }
        CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        h.onCartRead = () -> {
        };

        assertThat(calls.stream().map(CompletableFuture::join).distinct()).hasSize(1);
        assertThat(reads).hasValue(1);
        assertThat(count("orders", "buyer_id = ?", buyer)).isEqualTo(1);
        // the order's own copy and the address book entry, once each
        assertThat(count("shipping_addresses", "user_id = ? AND saved = FALSE", buyer)).isEqualTo(1);
        assertThat(count("shipping_addresses", "user_id = ? AND saved = TRUE", buyer)).isEqualTo(1);
        assertThat(count("outbox_events", "dedup_key = ?", "order-placed:" + calls.get(0).join())).isEqualTo(1);
        assertThat(jdbc(h.order).queryForObject("SELECT payload FROM outbox_events WHERE dedup_key = ?", String.class,
                "order-placed:" + calls.get(0).join()))
                .contains("\"cartItemId\":77").contains("\"revision\":3");
    }

    @Test
    void retryAfterALostResponse_returnsTheOrderEvenThoughTheCartIsEmptyNow() {
        cartWithStockedProduct();
        long buyer = SagaHarness.nextId();
        long first = place(buyer, "lost-response-1", "S").getId();
        h.cartJson = "{\"items\":[],\"total\":0}";
        int cartCalls = h.cartCalls().size();

        Order retried = place(buyer, "lost-response-1", "S");

        assertThat(retried.getId()).isEqualTo(first);
        assertThat(retried.getItems()).hasSize(1); // readable after the transaction ended
        assertThat(retried.getShippingAddress().getStreet()).isEqualTo("S");
        assertThat(h.cartCalls()).hasSize(cartCalls);
        assertThat(count("orders", "buyer_id = ?", buyer)).isEqualTo(1);
    }

    @Test
    void sameKeyForADifferentRequestIsRejected() {
        cartWithStockedProduct();
        long buyer = SagaHarness.nextId();
        place(buyer, "conflict-0001", "S");

        assertThatThrownBy(() -> place(buyer, "conflict-0001", "Another street"))
                .hasMessageContaining("different checkout request");
        assertThat(count("orders", "buyer_id = ?", buyer)).isEqualTo(1);
    }

    @Test
    void keysAreScopedToTheBuyer_andCaseSensitive() {
        cartWithStockedProduct();
        long one = SagaHarness.nextId();
        long other = SagaHarness.nextId();

        long a = place(one, "shared-key-1", "S").getId();
        long b = place(other, "shared-key-1", "S").getId();
        long c = place(one, "SHARED-KEY-1", "S").getId();

        assertThat(List.of(a, b, c)).doesNotHaveDuplicates();
    }

    @Test
    void aFailedCheckoutLeavesTheKeyUsable() {
        long buyer = SagaHarness.nextId();
        h.cartJson = "{\"items\":[],\"total\":0}";
        assertThatThrownBy(() -> place(buyer, "retry-after-failure", "S")).hasMessageContaining("empty cart");

        cartWithStockedProduct();
        place(buyer, "retry-after-failure", "S");

        assertThat(count("orders", "buyer_id = ?", buyer)).isEqualTo(1);
    }

    @Test
    void aWaitingDuplicateTakesOverWhenTheFirstRequestFails() throws Exception {
        cartWithStockedProduct();
        long buyer = SagaHarness.nextId();
        AtomicInteger reads = new AtomicInteger();
        h.onCartRead = () -> {
            if (reads.incrementAndGet() == 1) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                throw new IllegalStateException("synthetic cart failure");
            }
        };

        var first = CompletableFuture.supplyAsync(() -> place(buyer, "takeover-001", "S"));
        Thread.sleep(500);
        var second = CompletableFuture.supplyAsync(() -> place(buyer, "takeover-001", "S"));

        assertThat(second.get(60, TimeUnit.SECONDS).getId()).isNotNull();
        assertThatThrownBy(() -> first.get(60, TimeUnit.SECONDS)).isInstanceOf(java.util.concurrent.ExecutionException.class);
        h.onCartRead = () -> {
        };
        assertThat(count("orders", "buyer_id = ?", buyer)).isEqualTo(1);
    }

    @Test
    void malformedKeysAreRejected() {
        for (String key : new String[] { null, "", "short", "has space in it", "x".repeat(129) }) {
            assertThatThrownBy(() -> place(SagaHarness.nextId(), key, "S")).hasMessageContaining("idempotencyKey");
        }
    }
}
