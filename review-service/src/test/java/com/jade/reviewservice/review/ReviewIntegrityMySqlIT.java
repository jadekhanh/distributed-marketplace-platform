package com.jade.reviewservice.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MySQLContainer;

import com.jade.reviewservice.client.CatalogServiceClient;
import com.jade.reviewservice.client.SellerServiceClient;
import com.jade.reviewservice.exception.ValidationException;
import com.jade.reviewservice.kafka.ReviewEventProducer;
import com.jade.reviewservice.security.CurrentUserService;

/** One review per user and product, on a real MySQL 8.4: for new requests and for data written before. */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false",
        "jwt.secret=test-only-synthetic-jwt-signing-key-not-for-deployment",
        "internal-auth.signing-key=test-only-synthetic-internal-key-review-service-0123456789abcdef"
})
class ReviewIntegrityMySqlIT {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    private static final String MIGRATIONS = "filesystem:"
            + Path.of("src/main/resources/db/migration").toAbsolutePath();

    static {
        MYSQL.start(); // Testcontainers removes it when the JVM exits
    }

    @MockitoBean CurrentUserService currentUser;
    @MockitoBean CatalogServiceClient catalog;
    @MockitoBean SellerServiceClient sellers;
    @MockitoBean ReviewEventProducer events;
    @Autowired ReviewService reviews;
    @Autowired ReviewRepository repository;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
        // the test classpath also carries other modules' migrations
        registry.add("spring.flyway.locations", () -> MIGRATIONS);
    }

    @Test
    void reviewsSentAtOnceByOneUserLeaveExactlyOne() {
        for (long product = 1; product <= 20; product++) {
            when(currentUser.getCurrentUserId()).thenReturn(7L);
            when(catalog.getProduct(any())).thenReturn(product(product));
            when(sellers.getSellerProfile(any())).thenReturn(seller());
            CyclicBarrier start = new CyclicBarrier(2);
            long id = product;

            List<CompletableFuture<Object>> both = List.of(1, 2).stream().map(n -> CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                    return (Object) reviews.createReview(new CreateReviewRequest(id, 4, "fine"));
                } catch (ValidationException refused) {
                    return (Object) refused;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            })).toList();

            assertThat(both.stream().map(CompletableFuture::join).filter(Review.class::isInstance)).hasSize(1);
            assertThat(repository.findByProductIdOrderByCreatedAtDesc(product)).hasSize(1);
        }
    }

    @Test
    void theDatabaseItselfRefusesAnOutOfRangeRating() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO reviews (user_id, product_id, rating, created_at)"
                + " VALUES (1, 999, 6, NOW())")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void upgradingKeepsTheNewestDuplicateAndSetsTheOthersAsideWithoutLosingThem() {
        try (MySQLContainer<?> old = new MySQLContainer<>("mysql:8.4")) {
            old.start();
            JdbcTemplate before = new JdbcTemplate(
                    new DriverManagerDataSource(old.getJdbcUrl(), old.getUsername(), old.getPassword()));
            flyway(old, "1").migrate();
            before.update("INSERT INTO reviews (id, user_id, product_id, rating, comment, created_at) VALUES"
                    + " (1, 7, 1, 2, 'first', NOW()), (2, 7, 1, 3, 'second', NOW()), (3, 7, 1, 4, 'newest', NOW()),"
                    + " (4, 8, 1, 5, 'other user', NOW()), (5, 9, 1, 11, 'impossible', NOW())");

            flyway(old, "latest").migrate();

            assertThat(before.queryForList("SELECT id FROM reviews ORDER BY id", Long.class))
                    .containsExactly(3L, 4L);
            assertThat(before.queryForList("SELECT CONCAT(id, ' ', reason, ' ', comment) FROM removed_reviews"
                    + " ORDER BY id", String.class)).containsExactly("1 DUPLICATE first", "2 DUPLICATE second",
                            "5 RATING_OUT_OF_RANGE impossible");
        }
    }

    private static CatalogServiceClient.ProductDto product(long id) {
        return new CatalogServiceClient.ProductDto(id, "p", BigDecimal.ONE, 1, 5L);
    }

    private static SellerServiceClient.SellerProfileDto seller() {
        return new SellerServiceClient.SellerProfileDto(5L, 50L, "s", true);
    }

    private static Flyway flyway(MySQLContainer<?> mysql, String target) {
        return Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations(MIGRATIONS).target(target).load();
    }
}
