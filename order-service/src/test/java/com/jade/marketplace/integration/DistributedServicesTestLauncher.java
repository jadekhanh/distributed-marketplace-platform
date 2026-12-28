package com.jade.marketplace.integration;

import java.util.UUID;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Test helper that starts inventory-service and payment-service in the same JVM
 * as an order-service integration test, sharing that test's embedded Kafka.
 *
 * One launcher instance is owned by one test class: it is created in
 * {@code @BeforeAll} and must be closed in {@code @AfterAll}. Each launch gets
 * its own uniquely named in-memory H2 databases, so nothing is shared between
 * launches, services, or test classes. Nothing here is static.
 */
public final class DistributedServicesTestLauncher implements AutoCloseable {

    private ConfigurableApplicationContext inventoryContext;
    private ConfigurableApplicationContext paymentContext;

    private DistributedServicesTestLauncher() {
    }

    /**
     * Starts both services against the embedded broker of the given (order-service)
     * test environment. If anything fails, whatever was started is closed before
     * the exception propagates.
     */
    public static DistributedServicesTestLauncher start(Environment environment) {
        IsolatedTestEnvironmentGuard.validateKafka(environment);
        DistributedServicesTestLauncher launcher = new DistributedServicesTestLauncher();
        try {
            launcher.launch(environment);
            return launcher;
        } catch (RuntimeException | Error e) {
            launcher.close();
            throw e;
        }
    }

    private void launch(Environment environment) {
        String id = UUID.randomUUID().toString().replace("-", "");
        String kafkaServers = environment.getProperty("spring.kafka.bootstrap-servers");
        String jwtSecret = environment.getProperty("jwt.secret");

        inventoryContext = start(com.jade.inventoryservice.InventoryServiceApplication.class, "inventory",
                "jdbc:h2:mem:inventory_" + id + ";MODE=MySQL", kafkaServers, jwtSecret,
                "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration");

        paymentContext = start(com.jade.paymentservice.PaymentServiceApplication.class, "payment",
                "jdbc:h2:mem:payment_" + id + ";MODE=MySQL", kafkaServers, jwtSecret);

        seedInventory();
    }

    /**
     * Starts one in-process service. Command-line arguments outrank environment
     * variables and system properties, and --spring.config.name replaces
     * "application" with a uniquely named file, so nothing is inherited from
     * order-service's application.yml (which shares its file name with the
     * services' own) or from the process environment.
     */
    private static ConfigurableApplicationContext start(Class<?> application, String service, String datasourceUrl,
            String kafkaServers, String jwtSecret, String... extraArgs) {
        IsolatedTestEnvironmentGuard.requireIsolatedH2Url(datasourceUrl, service + " datasource url");
        String configName = service + "-launcher-test";
        String[] args = concat(new String[] {
                "--spring.config.name=" + configName,
                "--spring.datasource.url=" + datasourceUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--spring.datasource.driver-class-name=org.h2.Driver",
                "--spring.jpa.hibernate.ddl-auto=update",
                "--spring.flyway.enabled=false",
                "--spring.kafka.bootstrap-servers=" + kafkaServers,
                "--spring.kafka.producer.bootstrap-servers=" + kafkaServers,
                "--spring.kafka.consumer.bootstrap-servers=" + kafkaServers,
                "--spring.kafka.admin.bootstrap-servers=" + kafkaServers,
                "--jwt.secret=" + jwtSecret,
                "--server.port=0"
        }, extraArgs);

        ConfigurableApplicationContext context = new SpringApplicationBuilder(application)
                .registerShutdownHook(false)
                .run(args);
        verifyEffectiveConfiguration(context, service, kafkaServers, jwtSecret);
        return context;
    }

    /** Confirms the started context uses its own identity and the intended isolated settings. Never prints values. */
    private static void verifyEffectiveConfiguration(ConfigurableApplicationContext context, String service,
            String kafkaServers, String jwtSecret) {
        Environment env = context.getEnvironment();
        require((service + "-service")
                .equals(env.getProperty("spring.application.name")), service, "spring.application.name");
        require((service + "-launcher-test").equals(env.getProperty("spring.config.name")), service,
                "spring.config.name");
        String url = env.getProperty("spring.datasource.url", "");
        require(url.startsWith("jdbc:h2:mem:" + service + "_"), service, "spring.datasource.url");
        require(kafkaServers != null && kafkaServers.equals(env.getProperty("spring.kafka.bootstrap-servers")), service,
                "spring.kafka.bootstrap-servers");
        require(jwtSecret != null && jwtSecret.equals(env.getProperty("jwt.secret")), service, "jwt.secret");
        require("false".equals(env.getProperty("spring.flyway.enabled")), service, "spring.flyway.enabled");
    }

    private static void require(boolean condition, String service, String property) {
        if (!condition) {
            throw new IllegalStateException(
                    "In-process " + service + " context has an unexpected effective value for " + property);
        }
    }

    /** Base URL of the in-process inventory-service (random loopback port). */
    public String inventoryBaseUrl() {
        return "http://127.0.0.1:" + inventoryContext.getEnvironment().getProperty("local.server.port");
    }

    /** Base URL of the in-process payment-service (random loopback port). */
    public String paymentBaseUrl() {
        return "http://127.0.0.1:" + paymentContext.getEnvironment().getProperty("local.server.port");
    }

    /**
     * Inserts test stock for product 1 (available 10, reserved 0) into this
     * launch's own inventory database.
     */
    private void seedInventory() {
        JdbcTemplate jdbcTemplate = inventoryContext.getBean(JdbcTemplate.class);
        jdbcTemplate.update(
                "INSERT INTO inventory (product_id, available_quantity, reserved_quantity, updated_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                1L, 10, 0);
    }

    private static String[] concat(String[] base, String... extra) {
        String[] merged = new String[base.length + extra.length];
        System.arraycopy(base, 0, merged, 0, base.length);
        System.arraycopy(extra, 0, merged, base.length, extra.length);
        return merged;
    }

    /**
     * Closes both contexts (payment first), ignoring individual failures so one
     * bad close cannot leak the other. Safe to call more than once.
     */
    @Override
    public void close() {
        closeQuietly(paymentContext);
        paymentContext = null;
        closeQuietly(inventoryContext);
        inventoryContext = null;
    }

    private static void closeQuietly(ConfigurableApplicationContext context) {
        if (context == null) {
            return;
        }
        try {
            context.close();
        } catch (RuntimeException ignored) {
            // best effort: continue closing the remaining context
        }
    }
}
