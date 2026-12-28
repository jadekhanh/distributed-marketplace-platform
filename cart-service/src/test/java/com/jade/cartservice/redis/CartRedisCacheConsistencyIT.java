package com.jade.cartservice.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.cartservice.cart.AddToCartRequest;
import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;
import com.jade.cartservice.cart.CartRepository;
import com.jade.cartservice.cart.CartService;
import com.jade.cartservice.cart.UpdateCartItemRequest;
import com.jade.cartservice.client.CatalogServiceClient;
import com.jade.cartservice.client.InventoryServiceClient;
import com.jade.cartservice.config.RedisConfig;
import com.jade.cartservice.security.CurrentUserService;

/**
 * Real CartService, real JPA repository (H2, no wrapping test transaction so entities are detached like
 * in production) and a REAL Redis 7 container owned by this class (loopback port, 128 MB cap, no host
 * mounts, stopped at JVM exit). Only the two HTTP collaborators and the identity lookup are doubles.
 */
@DataJpaTest(properties = { "spring.flyway.enabled=false", "spring.test.database.replace=none" })
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({ CartService.class, CartCacheService.class, CartCacheSerializer.class, RedisConfig.class,
        CartRedisCacheConsistencyIT.Config.class })
class CartRedisCacheConsistencyIT {

    private static GenericContainer<?> redis;

    @BeforeAll
    static void startRedis() {
        redis = new GenericContainer<>(DockerImageName.parse("redis:7"))
                .withExposedPorts(6379)
                .withReuse(false)
                .withCommand("redis-server", "--save", "", "--appendonly", "no")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(128L * 1024 * 1024)
                        .withMemorySwap(128L * 1024 * 1024)
                        .withPortBindings(new com.github.dockerjava.api.model.PortBinding(
                                com.github.dockerjava.api.model.Ports.Binding.bindIp("127.0.0.1"),
                                new com.github.dockerjava.api.model.ExposedPort(6379))));
        redis.start();
    }

    @AfterAll
    static void stopRedis() {
        if (redis != null) {
            redis.stop();
        }
    }

    @DynamicPropertySource
    static void redisProps(DynamicPropertyRegistry r) {
        // the container binds 127.0.0.1:<random>; read the mapped port after start
        r.add("spring.data.redis.host", () -> "127.0.0.1");
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @TestConfiguration
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }

        @Bean LettuceConnectionFactory redisConnectionFactory() {
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", redis.getMappedPort(6379)));
        }
    }

    @MockitoBean CurrentUserService currentUser;
    @MockitoBean CatalogServiceClient catalog;
    @MockitoBean InventoryServiceClient inventory;

    @MockitoSpyBean CartCacheSerializer serializer;

    @Autowired CartService service;
    @Autowired CartRepository carts;
    @Autowired RedisTemplate<String, String> redisTemplate;
    @Autowired CartCacheService cache;
    @Autowired JdbcTemplate jdbc;

    long userId;

    @BeforeEach
    void freshUser() {
        userId = 10_000 + Math.abs(UUID.randomUUID().getLeastSignificantBits() % 1_000_000);
        org.mockito.Mockito.when(currentUser.getCurrentUserId()).thenReturn(userId);
    }

    private String key() { return "cart:user:" + userId; }

    private static void sameCart(Cart a, Cart b) {
        assertThat(b.getId()).isEqualTo(a.getId());
        assertThat(b.getUserId()).isEqualTo(a.getUserId());
        assertThat(b.getUpdatedAt()).isEqualTo(a.getUpdatedAt());
        assertThat(b.getItems()).extracting(CartItem::getId).containsExactlyElementsOf(a.getItems().stream().map(CartItem::getId).toList());
        assertThat(b.getItems()).extracting(CartItem::getProductId).containsExactlyElementsOf(a.getItems().stream().map(CartItem::getProductId).toList());
        assertThat(b.getItems()).extracting(CartItem::getQuantity).containsExactlyElementsOf(a.getItems().stream().map(CartItem::getQuantity).toList());
    }

    @Test
    void firstDatabaseReadAndLaterCacheHitReturnTheSamePersistedValues() {
        Cart saved = service.addToCart(new AddToCartRequest(7L, 2));
        assertThat(redisTemplate.hasKey(key())).as("mutation invalidates the cache").isFalse();

        Cart fromDb = service.getCart();                       // miss -> MySQL(H2) -> cache fill
        assertThat(redisTemplate.hasKey(key())).isTrue();
        assertThat(fromDb.getItems()).hasSize(1);
        assertThat(fromDb.getItems().get(0).getId()).isNotNull().isEqualTo(saved.getItems().get(0).getId());

        // make the database disagree with the cache to PROVE the next read is served by Redis
        jdbc.update("UPDATE cart_items SET quantity = 99 WHERE cart_id = ?", fromDb.getId());
        Cart fromCache = service.getCart();
        sameCart(fromDb, fromCache);
        assertThat(fromCache.getItems().get(0).getQuantity()).isEqualTo(2); // cached value, not the tampered row
        assertThat(fromCache.getUpdatedAt()).isEqualTo(fromDb.getUpdatedAt()).isEqualTo(carts.findById(fromDb.getId()).orElseThrow().getUpdatedAt());
    }

    @Test
    void quantityUpdateKeepsTheItemIdAndNextReadsAreFreshAndConsistent() {
        service.addToCart(new AddToCartRequest(7L, 2));
        Cart before = service.getCart();
        Long itemId = before.getItems().get(0).getId();

        service.updateCart(new UpdateCartItemRequest(7L, 5));
        assertThat(redisTemplate.hasKey(key())).isFalse();

        Cart afterDb = service.getCart();
        assertThat(afterDb.getItems()).hasSize(1);
        assertThat(afterDb.getItems().get(0).getQuantity()).isEqualTo(5);
        assertThat(afterDb.getItems().get(0).getId()).as("updated, not re-inserted").isEqualTo(itemId);
        assertThat(afterDb.getUpdatedAt()).isAfterOrEqualTo(before.getUpdatedAt());
        sameCart(afterDb, service.getCart());                  // cache hit equals database read
    }

    @Test
    void mutationAfterACacheHitDoesNotReinsertItemsUnderNewIds() {
        service.addToCart(new AddToCartRequest(7L, 1));
        service.addToCart(new AddToCartRequest(8L, 1));
        Cart warm = service.getCart();
        service.getCart();                                     // cache hit
        List<Long> ids = warm.getItems().stream().map(CartItem::getId).toList();

        service.updateCart(new UpdateCartItemRequest(8L, 3));  // used to run on a detached cache copy
        Cart after = service.getCart();
        assertThat(after.getItems()).extracting(CartItem::getId).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = ?", Integer.class, after.getId())).isEqualTo(2);
    }

    @Test
    void removedItemDoesNotComeBackFromTheCache() {
        service.addToCart(new AddToCartRequest(7L, 1));
        service.addToCart(new AddToCartRequest(8L, 1));
        service.getCart();
        service.getCart();                                     // warm cache with two items

        service.removeFromCart(7L);
        Cart afterDb = service.getCart();
        assertThat(afterDb.getItems()).extracting(CartItem::getProductId).containsExactly(8L);
        Cart afterCache = service.getCart();
        sameCart(afterDb, afterCache);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = ?", Integer.class, afterDb.getId())).isEqualTo(1);
    }

    @Test
    void clearedCartIsEmptyOnEveryLaterReadIncludingCacheHits() {
        service.addToCart(new AddToCartRequest(7L, 2));
        service.addToCart(new AddToCartRequest(8L, 1));
        service.getCart();
        service.getCart();

        service.removeAllFromCart();
        assertThat(redisTemplate.hasKey(key())).isFalse();
        Cart afterDb = service.getCart();
        assertThat(afterDb.getItems()).isEmpty();
        Cart afterCache = service.getCart();
        assertThat(afterCache.getItems()).isEmpty();
        sameCart(afterDb, afterCache);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = ?", Integer.class, afterDb.getId())).isZero();
    }

    @Test
    void legacyCacheEntryIsDiscardedAndReplacedFromTheDatabase() {
        service.addToCart(new AddToCartRequest(7L, 2));
        Cart db = service.getCart();
        redisTemplate.opsForValue().set(key(),
                "{\"id\":" + db.getId() + ",\"userId\":" + userId + ",\"items\":[{\"productId\":7,\"quantity\":42}]}",
                Duration.ofMinutes(5));

        Cart read = service.getCart();
        assertThat(read.getItems().get(0).getQuantity()).as("legacy quantity 42 is ignored").isEqualTo(2);
        assertThat(read.getItems().get(0).getId()).isNotNull();
        assertThat(redisTemplate.opsForValue().get(key())).contains("\"version\":" + CartCacheSnapshot.VERSION);
        assertThat(redisTemplate.getExpire(key())).isPositive();
    }

    @Test
    void anotherUsersSnapshotUnderMyKeyIsNeverServed() {
        service.addToCart(new AddToCartRequest(7L, 2));
        Cart mine = service.getCart();
        Cart foreign = Cart.restored(mine.getId(), userId + 1, mine.getUpdatedAt());
        foreign.restoreItem(CartItem.restored(555L, 77L, 9));
        cache.cacheCart(userId, new CartCacheSerializer(new ObjectMapper()).serialize(foreign));

        Cart read = service.getCart();
        assertThat(read.getUserId()).isEqualTo(userId);
        assertThat(read.getItems()).extracting(CartItem::getProductId).containsExactly(7L);
    }

    @Test
    void validationIsNotWeakenedByTheCache() {
        service.addToCart(new AddToCartRequest(7L, 1));
        service.getCart();
        assertThatThrownBy(() -> service.updateCart(new UpdateCartItemRequest(7L, 0))).hasMessageContaining("at least 1");
        assertThatThrownBy(() -> service.updateCart(new UpdateCartItemRequest(999L, 1))).hasMessageContaining("not found in cart");
    }

    @Test
    void readThatStartedBeforeAMutationCannotRefillTheCacheWithTheOldCart() {
        service.addToCart(new AddToCartRequest(7L, 2));
        // the reader has loaded the cart from the database; a mutation commits and evicts before it writes the cache
        java.util.concurrent.atomic.AtomicBoolean mutated = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(invocation -> {
            if (mutated.compareAndSet(false, true)) {
                // another request: its own thread, so its own transaction
                java.util.concurrent.CompletableFuture
                        .runAsync(() -> service.updateCart(new UpdateCartItemRequest(7L, 5))).join();
            }
            return invocation.callRealMethod();
        }).when(serializer).serialize(org.mockito.ArgumentMatchers.any());

        service.getCart();

        assertThat(mutated).isTrue();
        assertThat(service.getCart().getItems()).extracting(CartItem::getQuantity).containsExactly(5);
    }
}
