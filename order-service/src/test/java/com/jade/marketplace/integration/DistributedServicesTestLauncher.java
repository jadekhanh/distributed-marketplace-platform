package com.jade.marketplace.integration;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Test helper that starts inventory-service and payment-service in the same JVM
 * as order-service integration tests
 *
 * Flow: test starts -> this launcher boots both services with shared H2
 * database (instead of MySQL) and
 * embedded Kafka -> seeds inventory for product 1 -> placeOrder test runs
 * through
 * real inventory/payment Kafka handlers -> test ends -> contexts are closed
 * 
 * H2 database lives in RAM, not on disk, named marketplace_test
 * Use this database to avoid: start a real MySQL server, run Docker on every
 * test, share 1 database instance between tests
 */
public final class DistributedServicesTestLauncher {

    private static final String TEST_DATASOURCE_URL = "jdbc:h2:mem:marketplace_test;DB_CLOSE_DELAY=-1;MODE=MySQL";

    private static ConfigurableApplicationContext inventoryContext;
    private static ConfigurableApplicationContext paymentContext;

    private DistributedServicesTestLauncher() {
    }

    /**
     * Starts inventory-service and payment-service once per test class if not
     * already running
     */
    public static void start(Environment environment) {
        if (inventoryContext != null) {
            return;
        }

        String kafkaServers = environment.getProperty("spring.kafka.bootstrap-servers");
        String[] sharedArgs = {
                "--spring.datasource.url=" + TEST_DATASOURCE_URL,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--spring.datasource.driver-class-name=org.h2.Driver",
                "--spring.jpa.hibernate.ddl-auto=update",
                "--spring.flyway.enabled=false",
                "--spring.kafka.bootstrap-servers=" + kafkaServers,
                "--server.port=0"
        };

        inventoryContext = new SpringApplicationBuilder(
                com.jade.inventoryservice.InventoryServiceApplication.class)
                .profiles("test")
                .run(concat(sharedArgs,
                        "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration"));

        paymentContext = new SpringApplicationBuilder(
                com.jade.paymentservice.PaymentServiceApplication.class)
                .profiles("test")
                .run(sharedArgs);

        seedInventory();
    }

    /**
     * Inserts test stock for product 1 so checkout can reserve inventory
     * product_id is 1, available_quantity is 10, reserved_quantity is 0
     * Need to seed inventory so checkout can reserve inventory inside
     * MarketplaceFlowIntegrationTest
     */
    private static void seedInventory() {
        JdbcTemplate jdbcTemplate = inventoryContext.getBean(JdbcTemplate.class);
        jdbcTemplate.update(
                "INSERT INTO inventory (product_id, available_quantity, reserved_quantity, updated_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                1L, 10, 0);
    }

    /**
     * Appends one extra Spring Boot argument to a base argument array
     */
    private static String[] concat(String[] base, String extra) {
        String[] merged = new String[base.length + 1];
        System.arraycopy(base, 0, merged, 0, base.length);
        merged[base.length] = extra;
        return merged;
    }

    /**
     * Shuts down both in-process service contexts after all integration tests
     * finish
     */
    public static void stop() {
        if (inventoryContext != null) {
            inventoryContext.close();
            inventoryContext = null;
        }
        if (paymentContext != null) {
            paymentContext.close();
            paymentContext = null;
        }
    }
}
