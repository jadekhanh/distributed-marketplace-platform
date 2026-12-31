package com.jade.marketplace.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

/** V5 applied to a database already holding orders in every status, as an upgrade finds it. */
class FulfillmentMigrationMySqlIT {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    static {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    void backfillsOneRowPerSellerFromTheOrderStatusAndChangesNothingElse() {
        JdbcTemplate jdbc = new JdbcTemplate(
                new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        flyway("4").migrate();

        List<String> statuses = List.of("PENDING", "PROCESSING", "CONFIRMED", "SHIPPED", "DELIVERED", "CANCELLED");
        jdbc.update("INSERT INTO shipping_addresses"
                + " (id, user_id, recipient_name, street, city, state, postal_code, country, created_at)"
                + " VALUES (1, 101, 'Test', '1 Street', 'City', 'ST', '00000', 'US', NOW())");
        long orderId = 0;
        for (String status : statuses) {
            orderId++;
            jdbc.update("INSERT INTO orders (id, buyer_id, status, total_amount, shipping_address_id, created_at)"
                    + " VALUES (?, 101, ?, 30.00, 1, NOW())", orderId, status);
            // seller 5 has two lines, seller 6 has one
            for (int seller : new int[] { 5, 6, 5 }) {
                jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, seller_profile_id, quantity,"
                        + " unit_price) VALUES (?, ?, 'Item', ?, 1, 10.00)", orderId, orderId * 10 + seller, seller);
            }
        }
        String contents = "SELECT CONCAT_WS(':', o.id, o.status, o.total_amount, i.id, i.seller_profile_id)"
                + " FROM orders o JOIN order_items i ON i.order_id = o.id ORDER BY i.id";
        List<String> before = jdbc.queryForList(contents, String.class);

        assertThat(flyway("latest").migrate().migrationsExecuted).isEqualTo(1);

        assertThat(jdbc.queryForList(contents, String.class)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT CONCAT_WS(':', order_id, seller_profile_id, status)"
                + " FROM order_fulfillments ORDER BY order_id, seller_profile_id", String.class))
                .containsExactly(
                        "1:5:PENDING", "1:6:PENDING", "2:5:PENDING", "2:6:PENDING", "3:5:PENDING", "3:6:PENDING",
                        "4:5:SHIPPED", "4:6:SHIPPED", "5:5:DELIVERED", "5:6:DELIVERED", "6:5:PENDING", "6:6:PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_fulfillments"
                + " WHERE shipped_at IS NOT NULL OR delivered_at IS NOT NULL", Integer.class)).isZero();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO order_fulfillments (order_id, seller_profile_id, status)"
                + " VALUES (1, 5, 'PENDING')")).isInstanceOf(DuplicateKeyException.class);
    }

    private static Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath())
                .target(target)
                .load();
    }
}
