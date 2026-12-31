package com.jade.marketplace.saga;

import static com.jade.marketplace.saga.SagaHarness.jdbc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderService;
import com.jade.marketplace.order.StuckOrderMonitor;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.user.Role;

/**
 * Upgrade of populated MySQL 8.4 databases. Accounts and grants come from the shipped scripts/mysql/init-accounts.sh.
 * The schema is first built up to the last pre-upgrade version (V1 and V2, unchanged since), filled with data, then
 * migrated with the migration accounts; the services then run on it with the runtime accounts.
 */
class PopulatedUpgradeMySqlIT {

    private static final List<String> SERVICES = List.of("order", "inventory", "payment", "cart");
    private static final Map<String, String> NEW_VERSIONS = Map.of("order", "5", "inventory", "3", "payment", "3",
            "cart", "3");
    private static final Map<String, String> PASSWORDS = new LinkedHashMap<>();

    private static MySQLContainer<?> mysql;
    private static final Map<String, String> BEFORE = new LinkedHashMap<>();
    private static SagaHarness h;

    private static String password(String service, String kind) {
        return PASSWORDS.get("MYSQL_" + service.toUpperCase() + "_" + kind + "_PASSWORD");
    }

    @BeforeAll
    static void upgrade() throws SQLException {
        for (String service : List.of("auth", "cart", "catalog", "inventory", "notification", "order", "payment",
                "review", "seller")) {
            for (String kind : List.of("APP", "MIGRATION")) {
                PASSWORDS.put("MYSQL_" + service.toUpperCase() + "_" + kind + "_PASSWORD",
                        "Syn" + UUID.randomUUID().toString().replace("-", ""));
            }
        }
        mysql = new MySQLContainer<>(DockerImageName.parse("mysql:8.4").asCompatibleSubstituteFor("mysql"))
                .withPassword("syn-" + UUID.randomUUID())
                .withEnv(PASSWORDS)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(Path.of("..", "scripts", "mysql", "init-accounts.sh"), 0755),
                        "/docker-entrypoint-initdb.d/01-init-accounts.sh")
                .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M", "--max-connections=80")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withMemory(1024L * 1024 * 1024).withMemorySwap(1024L * 1024 * 1024));
        mysql.start();

        for (String service : SERVICES) {
            assertThat(flyway(service).target("2").load().migrate().migrationsExecuted).isEqualTo(2);
        }
        populate();
        for (String service : SERVICES) {
            BEFORE.put(service, dump(service));
        }
        for (String service : SERVICES) {
            Flyway latest = flyway(service).load();
            assertThat(latest.migrate().success).isTrue();
            latest.validate(); // the V1 and V2 checksums recorded before the upgrade still match
            assertThat(latest.info().current().getVersion().getVersion()).isEqualTo(NEW_VERSIONS.get(service));
        }
    }

    @AfterAll
    static void stop() {
        if (h != null) {
            h.close();
        }
        if (mysql != null) {
            mysql.stop();
        }
    }

    private static String url(String service) {
        return "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/marketplace_" + service;
    }

    private static FluentConfiguration flyway(String service) {
        return Flyway.configure()
                .dataSource(url(service), "mp_" + service + "_migrate", password(service, "MIGRATION"))
                .locations("filesystem:" + Path.of("..", service + "-service", "src", "main", "resources", "db",
                        "migration").toAbsolutePath());
    }

    private static Connection asApp(String service) throws SQLException {
        return DriverManager.getConnection(url(service), "mp_" + service + "_app", password(service, "APP"));
    }

    private static void run(String service, String... statements) throws SQLException {
        try (Connection connection = asApp(service); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static void populate() throws SQLException {
        run("order",
                "INSERT INTO shipping_addresses VALUES (1, 9, 'R', 'S', 'C', 'ST', '0', 'X', '0', 1, 1, '2026-01-01')",
                "INSERT INTO orders VALUES (1, 9, 1, 'CONFIRMED', 20.00, '2026-01-01'),"
                        + " (2, 9, 1, 'CANCELLED', 10.00, '2026-01-02'), (3, 9, NULL, 'DELIVERED', 10.00, '2026-01-03'),"
                        + " (4, 9, 1, 'PENDING', 10.00, '2026-01-04')",
                "INSERT INTO order_items VALUES (1, 1, 500, 'P', 1, 2, 10.00), (2, 2, 500, 'P', 1, 1, 10.00),"
                        + " (3, 3, 500, 'P', 1, 1, 10.00), (4, 4, 500, 'P', 1, 1, 10.00)",
                "INSERT INTO processed_kafka_events VALUES (1, 'order-service-payment-processed',"
                        + " 'payment-processed:1', '2026-01-01')");
        run("inventory",
                "INSERT INTO inventory VALUES (1, 500, 7, 0, '2026-01-01')",
                "INSERT INTO order_reservations (order_id, product_id, quantity, status) VALUES"
                        + " (1, 500, 2, 'CONFIRMED'), (2, 500, 1, 'RELEASED'), (3, 500, 1, 'CONFIRMED')",
                "INSERT INTO processed_kafka_events VALUES (1, 'inventory-service-order-placed', 'order-placed:1',"
                        + " '2026-01-01')");
        run("payment",
                "INSERT INTO payments (order_id, total_amount, status, transaction_id, created_at) VALUES"
                        + " (1, 20.00, 'COMPLETED', 't1', '2026-01-01'), (2, 10.00, 'REFUNDED', 't2', '2026-01-02'),"
                        + " (3, 10.00, 'COMPLETED', 't3', '2026-01-03'), (4, 10.00, 'FAILED', NULL, '2026-01-04')");
        run("cart",
                "INSERT INTO carts VALUES (1, 9, '2026-01-01')",
                "INSERT INTO cart_items VALUES (1, 1, 500, 2), (2, 1, 501, 1)");
    }

    /** Every pre-upgrade row and column. */
    private static String dump(String service) throws SQLException {
        Map<String, List<String>> tables = Map.of(
                "order", List.of("shipping_addresses", "orders", "order_items", "processed_kafka_events"),
                "inventory", List.of("inventory", "order_reservations", "processed_kafka_events"),
                "payment", List.of("payments", "processed_kafka_events"),
                "cart", List.of("carts", "cart_items", "processed_kafka_events"));
        StringBuilder out = new StringBuilder();
        try (Connection connection = asApp(service); Statement statement = connection.createStatement()) {
            for (String table : tables.get(service)) {
                String columns = table.equals("cart_items") ? "id, cart_id, product_id, quantity" : "*";
                try (var rows = statement.executeQuery("SELECT " + columns + " FROM " + table + " ORDER BY id")) {
                    while (rows.next()) {
                        List<String> values = new ArrayList<>();
                        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                            values.add(String.valueOf(rows.getString(i)));
                        }
                        out.append(table).append(values).append('\n');
                    }
                }
            }
        }
        return out.toString();
    }

    @Test
    void upgradeKeepsData_isNotReapplied_andServicesRunOnItWithTheirRuntimeAccounts() throws Exception {
        for (String service : SERVICES) {
            assertThat(dump(service)).as(service).isEqualTo(BEFORE.get(service));
            assertThat(flyway(service).load().migrate().migrationsExecuted).as("restart, " + service).isZero();
            assertThatThrownBy(() -> run(service, "CREATE TABLE not_allowed (id INT)")).hasMessageContaining("denied");
        }
        run("cart", "UPDATE cart_items SET quantity = quantity, revision = revision + 1 WHERE id = 1");

        // boots with ddl-auto=validate and re-runs Flyway with the migration accounts
        h = SagaHarness.start(new SagaHarness.Existing(mysql, service -> List.of(
                "--spring.datasource.username=mp_" + service + "_app",
                "--spring.datasource.password=" + password(service, "APP"),
                "--spring.flyway.user=mp_" + service + "_migrate",
                "--spring.flyway.password=" + password(service, "MIGRATION"))));

        assertThat(h.order.getBean(StuckOrderMonitor.class).findStuck()).extracting(Order::getId).containsExactly(4L);
        assertThat(jdbc(h.order).queryForList("SELECT status FROM orders ORDER BY id", String.class))
                .containsExactly("CONFIRMED", "CANCELLED", "DELIVERED", "PENDING");

        // a pre-upgrade confirmed order has no order_*_state row; cancelling it must still compensate
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(9L, "b@example.test", List.of(Role.BUYER)), null, List.of()));
        try {
            h.order.getBean(OrderService.class).cancelOrder(1L);
        } finally {
            SecurityContextHolder.clearContext();
        }
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(jdbc(h.inventory).queryForObject("SELECT CONCAT(available_quantity, '/', reserved_quantity)"
                    + " FROM inventory WHERE product_id = 500", String.class)).isEqualTo("9/0");
            assertThat(jdbc(h.payment).queryForList("SELECT status FROM payments ORDER BY order_id", String.class))
                    .containsExactly("REFUNDED", "REFUNDED", "COMPLETED", "FAILED");
        });
    }
}
