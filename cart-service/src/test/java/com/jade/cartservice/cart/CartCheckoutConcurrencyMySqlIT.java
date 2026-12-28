package com.jade.cartservice.cart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.cartservice.client.CatalogServiceClient;
import com.jade.cartservice.client.InventoryServiceClient;
import com.jade.cartservice.kafka.OrderPlacedConsumer;
import com.jade.cartservice.kafka.idempotency.KafkaIdempotencyService;
import com.jade.cartservice.redis.CartCacheSerializer;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.cartservice.security.CurrentUserService;
import com.jade.marketplace.shared.kafka.events.CheckoutCartLine;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;

/**
 * Cart mutations racing the asynchronous checkout clearing, on real MySQL 8.4 with the shipped migrations. The race
 * is forced by running the other actor from inside the stock check, which every quantity mutation performs between
 * reading the cart and writing it.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({ CartService.class, CartCacheSerializer.class, OrderPlacedConsumer.class, KafkaIdempotencyService.class,
        CartCheckoutConcurrencyMySqlIT.Config.class })
class CartCheckoutConcurrencyMySqlIT {

    private static final AtomicLong IDS = new AtomicLong(5000);
    private static final MySQLContainer<?> MYSQL = mysql();

    private static MySQLContainer<?> mysql() {
        MySQLContainer<?> container = new MySQLContainer<>(
                DockerImageName.parse("mysql:8.4").asCompatibleSubstituteFor("mysql"))
                .withPassword("syn-" + UUID.randomUUID())
                .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withMemory(768L * 1024 * 1024).withMemorySwap(768L * 1024 * 1024));
        container.start(); // removed by Testcontainers when the JVM exits
        return container;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", MYSQL::getJdbcUrl);
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        r.add("spring.flyway.enabled", () -> "true");
        r.add("spring.flyway.user", MYSQL::getUsername);
        r.add("spring.flyway.password", MYSQL::getPassword);
    }

    @TestConfiguration
    static class Config {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @MockitoBean CurrentUserService currentUser;
    @MockitoBean CatalogServiceClient catalog;
    @MockitoBean InventoryServiceClient inventory;
    @MockitoBean CartCacheService cache;

    @Autowired CartService service;
    @Autowired CartRepository carts;
    @Autowired OrderPlacedConsumer consumer;

    private long user;

    @BeforeEach
    void buyer() {
        user = IDS.incrementAndGet();
        when(currentUser.getCurrentUserId()).thenReturn(user);
    }

    private void cartWith(long... productAndQuantity) {
        Cart cart = new Cart(user);
        for (int i = 0; i < productAndQuantity.length; i += 2) {
            cart.addItem(new CartItem(productAndQuantity[i], (int) productAndQuantity[i + 1]));
        }
        carts.saveAndFlush(cart);
    }

    /** The event a checkout of these lines would publish now: it names the cart rows as they are. */
    private OrderPlacedEvent ordered(OrderLineItemEvent... lines) {
        List<CartItem> rows = carts.findByUserId(user).orElseThrow().getItems();
        return new OrderPlacedEvent(IDS.incrementAndGet(), user, BigDecimal.TEN, List.of(lines),
                java.util.Arrays.stream(lines).map(line -> {
                    CartItem row = rows.stream().filter(r -> r.getProductId().equals(line.productId())).findFirst()
                            .orElseThrow();
                    return new CheckoutCartLine(row.getId(), row.getProductId(), row.getRevision(), line.quantity());
                }).toList());
    }

    /** Runs {@code action} on another thread the first time a mutation checks stock. */
    private void duringStockCheck(Runnable action) {
        boolean[] done = { false };
        doAnswer(call -> {
            if (!done[0]) {
                done[0] = true;
                CompletableFuture.runAsync(action).get(20, TimeUnit.SECONDS);
            }
            return null;
        }).when(inventory).validateAvailableStock(anyLong(), anyInt());
    }

    private void assertCart(org.assertj.core.groups.Tuple... expected) {
        assertThat(carts.findByUserId(user).orElseThrow().getItems())
                .extracting(CartItem::getProductId, CartItem::getQuantity)
                .containsExactlyInAnyOrder(expected);
    }

    @Test
    void editOfAnotherItemWhileClearingRuns_doesNotResurrectOrderedItems() {
        cartWith(1, 2, 2, 1);
        OrderPlacedEvent event = ordered(new OrderLineItemEvent(1L, 2));
        duringStockCheck(() -> consumer.handleOrderPlaced(event));

        service.updateCart(new UpdateCartItemRequest(2L, 3));

        assertCart(tuple(2L, 3));
    }

    @Test
    void addOfTheOrderedProductWhileClearingRuns_keepsOnlyTheNewUnits() {
        cartWith(1, 2);
        OrderPlacedEvent event = ordered(new OrderLineItemEvent(1L, 2));
        duringStockCheck(() -> consumer.handleOrderPlaced(event));

        service.addToCart(new AddToCartRequest(1L, 3));

        assertCart(tuple(1L, 3));
    }

    @Test
    void concurrentAdds_loseNeitherUpdate() throws Exception {
        cartWith(1, 1);
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        doAnswer(call -> {
            bothHaveRead.await(20, TimeUnit.SECONDS);
            return null;
        }).when(inventory).validateAvailableStock(anyLong(), anyInt());

        var first = CompletableFuture.runAsync(() -> service.addToCart(new AddToCartRequest(1L, 1)));
        var second = CompletableFuture.runAsync(() -> service.addToCart(new AddToCartRequest(1L, 1)));
        CompletableFuture.allOf(first, second).get(40, TimeUnit.SECONDS);

        assertCart(tuple(1L, 3));
    }

    @Test
    void eventFromBeforeTheUpgrade_doesNotTouchTheCurrentCart() {
        cartWith(1, 2);

        // the shape of every order-placed event already in Kafka history: product and quantity only
        consumer.handleOrderPlaced(new OrderPlacedEvent(IDS.incrementAndGet(), user, BigDecimal.TEN,
                List.of(new OrderLineItemEvent(1L, 2))));

        assertCart(tuple(1L, 2));
    }

    @Test
    void addToAPartlyOrderedRowWhileClearingRuns_doesNotRestoreTheOrderedUnits() {
        cartWith(1, 5);
        OrderPlacedEvent event = ordered(new OrderLineItemEvent(1L, 2));
        duringStockCheck(() -> consumer.handleOrderPlaced(event));

        service.addToCart(new AddToCartRequest(1L, 1));

        assertCart(tuple(1L, 4));
    }

    @Test
    void redeliveredEvent_subtractsOnce() {
        cartWith(1, 5);
        OrderPlacedEvent event = ordered(new OrderLineItemEvent(1L, 2));

        consumer.handleOrderPlaced(event);
        consumer.handleOrderPlaced(event);

        assertCart(tuple(1L, 3));
    }

    @Test
    void lateEvent_leavesAProductThatWasRemovedAndAddedAgain() {
        cartWith(1, 2);
        OrderPlacedEvent event = ordered(new OrderLineItemEvent(1L, 2));
        service.removeFromCart(1L);
        service.addToCart(new AddToCartRequest(1L, 2));

        consumer.handleOrderPlaced(event);

        assertCart(tuple(1L, 2));
    }

    @Test
    void lateEvent_leavesAQuantityTheBuyerSetAfterCheckout() {
        cartWith(1, 2);
        OrderPlacedEvent event = ordered(new OrderLineItemEvent(1L, 2));
        service.updateCart(new UpdateCartItemRequest(1L, 4));

        consumer.handleOrderPlaced(event);

        assertCart(tuple(1L, 4));
    }

    @Test
    void secondCheckoutOfTheSameUnits_doesNotTakeUnitsAddedLater() {
        cartWith(1, 2);
        OrderPlacedEvent first = ordered(new OrderLineItemEvent(1L, 2));
        OrderPlacedEvent second = ordered(new OrderLineItemEvent(1L, 2));
        service.addToCart(new AddToCartRequest(1L, 3));

        consumer.handleOrderPlaced(first);
        consumer.handleOrderPlaced(second);

        assertCart(tuple(1L, 3));
    }

    @Test
    void checkoutReadCarriesRowIdentity_andClearingEvictsTheCache() {
        cartWith(1, 2);
        assertThat(service.getCartForCheckout().getItems()).allSatisfy(item -> assertThat(item.getId()).isNotNull());

        consumer.handleOrderPlaced(ordered(new OrderLineItemEvent(1L, 2)));

        assertThat(carts.findByUserId(user).orElseThrow().getItems()).isEmpty();
        org.mockito.Mockito.verify(cache).removeCart(user);
    }
}
