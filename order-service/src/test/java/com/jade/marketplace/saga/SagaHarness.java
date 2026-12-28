package com.jade.marketplace.saga;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.sun.net.httpserver.HttpServer;

/**
 * order-, inventory- and payment-service in one JVM against a MySQL 8.4 container and an embedded Kafka broker that
 * this harness owns. Each service gets its own database, migrated by its own shipped Flyway scripts and validated by
 * Hibernate. Nothing outside the JVM and the owned container is reachable: the only HTTP collaborator stubbed here
 * is cart-service, on a loopback port.
 */
final class SagaHarness implements AutoCloseable {

    private static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    private static final AtomicLong IDS = new AtomicLong(1000);

    private final String password = "syn-" + UUID.randomUUID();
    private MySQLContainer<?> mysql;
    private EmbeddedKafkaKraftBroker kafka;
    private HttpServer cartStub;
    private final List<String> cartCalls = new CopyOnWriteArrayList<>();
    volatile String cartJson = "{\"items\":[],\"total\":0}";

    /** Test hook run while a checkout is reading the cart. */
    volatile Runnable onCartRead = () -> {
    };
    private final ExecutorService cartPool = Executors.newCachedThreadPool();

    ConfigurableApplicationContext order;
    ConfigurableApplicationContext inventory;
    ConfigurableApplicationContext payment;

    static long nextId() {
        return IDS.incrementAndGet();
    }

    /** Databases that already exist, with the runtime and migration account of each service. */
    record Existing(MySQLContainer<?> mysql, java.util.function.Function<String, List<String>> credentialArgs) {
    }

    private Existing existing;

    static SagaHarness start(String... extraArgs) {
        return start((Existing) null, extraArgs);
    }

    static SagaHarness start(Existing existing, String... extraArgs) {
        SagaHarness h = new SagaHarness();
        h.existing = existing;
        try {
            h.launch(extraArgs);
            return h;
        } catch (RuntimeException | Error e) {
            h.close();
            throw e;
        }
    }

    private void launch(String[] extraArgs) {
        mysql = existing != null ? existing.mysql() : startMySql();
        kafka = new EmbeddedKafkaKraftBroker(1, KafkaTopics.PARTITIONS, KafkaTopics.ALL.toArray(String[]::new));
        kafka.afterPropertiesSet();
        startCartStub();

        if (existing == null) {
            createScratchDatabases();
        }

        inventory = service(com.jade.inventoryservice.InventoryServiceApplication.class, "inventory-launcher-test",
                "saga_inventory", "inventory-service", extraArgs,
                "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration");
        payment = service(com.jade.paymentservice.PaymentServiceApplication.class, "payment-launcher-test",
                "saga_payment", "payment-service", extraArgs);
        String unreachable = "http://localhost:1";
        order = service(com.jade.marketplace.MarketplaceApplication.class, "order-saga-test", "saga_order",
                "order-service", extraArgs,
                "--services.cart-service.url=http://127.0.0.1:" + cartStub.getAddress().getPort(),
                "--services.inventory-service.url=http://127.0.0.1:"
                        + inventory.getEnvironment().getProperty("local.server.port"),
                "--services.seller-service.url=" + unreachable,
                "--services.notification-service.url=" + unreachable,
                "--services.payment-service.url=" + unreachable,
                "--services.auth-service.url=" + unreachable);
    }

    private MySQLContainer<?> startMySql() {
        MySQLContainer<?> container = new MySQLContainer<>(DockerImageName.parse("mysql:8.4").asCompatibleSubstituteFor("mysql"))
                .withDatabaseName("saga_bootstrap")
                .withPassword(password)
                .withReuse(false)
                .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M", "--max-connections=80")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withMemory(1024L * 1024 * 1024).withMemorySwap(1024L * 1024 * 1024)
                        .withPublishAllPorts(false)
                        .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), new ExposedPort(3306))));
        container.start();
        return container;
    }

    private void createScratchDatabases() {
        try (var con = mysql.createConnection(""); var st = con.createStatement()) {
            st.execute("SELECT 1");
        } catch (Exception e) {
            throw new IllegalStateException("MySQL container not reachable", e);
        }
        for (String db : List.of("saga_order", "saga_inventory", "saga_payment")) {
            rootSql("CREATE DATABASE " + db + " CHARACTER SET utf8mb4");
        }
    }

    private ConfigurableApplicationContext service(Class<?> app, String configName, String database, String module,
            String[] extraArgs, String... serviceArgs) {
        Path migrations = Path.of("..", module, "src", "main", "resources", "db", "migration").toAbsolutePath();
        if (!Files.isDirectory(migrations)) {
            throw new IllegalStateException("migration directory not found for " + module);
        }
        String brokers = kafka.getBrokersAsString();
        List<String> args = new ArrayList<>(List.of(
                "--spring.config.name=" + configName,
                "--spring.datasource.hikari.maximum-pool-size=12",
                "--spring.jpa.hibernate.ddl-auto=validate",
                "--spring.flyway.enabled=true",
                "--spring.flyway.locations=filesystem:" + migrations,
                "--spring.kafka.bootstrap-servers=" + brokers,
                "--spring.kafka.producer.bootstrap-servers=" + brokers,
                "--spring.kafka.consumer.bootstrap-servers=" + brokers,
                "--spring.kafka.admin.bootstrap-servers=" + brokers,
                "--jwt.secret=" + JWT,
                "--logging.level.root=WARN",
                "--server.port=0"));
        String url = "--spring.datasource.url=jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/";
        if (existing == null) {
            args.addAll(List.of(url + database, "--spring.datasource.username=root",
                    "--spring.datasource.password=" + password, "--spring.flyway.user=root",
                    "--spring.flyway.password=" + password));
        } else {
            String name = module.replace("-service", "");
            args.add(url + "marketplace_" + name);
            args.addAll(existing.credentialArgs().apply(name));
        }
        args.addAll(List.of(serviceArgs));
        args.addAll(List.of(extraArgs));
        return new SpringApplicationBuilder(app).registerShutdownHook(false).run(args.toArray(String[]::new));
    }

    private void startCartStub() {
        try {
            cartStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        // concurrent checkouts must be able to reach the stub at the same time
        cartStub.setExecutor(cartPool);
        cartStub.createContext("/", exchange -> {
            onCartRead.run();
            cartCalls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            byte[] body = cartJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if ("GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        cartStub.start();
    }

    List<String> cartCalls() {
        return cartCalls;
    }

    /** Stops every Kafka listener so a test can deliver events itself, in an order and concurrency it controls. */
    void stopListeners() {
        for (var context : List.of(order, inventory, payment)) {
            context.getBean(KafkaListenerEndpointRegistry.class).stop();
        }
    }

    String brokers() {
        return kafka.getBrokersAsString();
    }

    static JdbcTemplate jdbc(ConfigurableApplicationContext context) {
        return context.getBean(JdbcTemplate.class);
    }

    private void rootSql(String sql) {
        try (var con = java.sql.DriverManager.getConnection(mysql.getJdbcUrl(), "root", password);
                var st = con.createStatement()) {
            st.execute(sql);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("scratch database setup failed", e);
        }
    }

    @Override
    public void close() {
        for (var context : new ConfigurableApplicationContext[] { order, payment, inventory }) {
            if (context != null) {
                context.close();
            }
        }
        if (cartStub != null) {
            cartStub.stop(0);
        }
        cartPool.shutdownNow();
        if (kafka != null) {
            kafka.destroy();
        }
        if (mysql != null && existing == null) {
            mysql.stop();
        }
    }
}
