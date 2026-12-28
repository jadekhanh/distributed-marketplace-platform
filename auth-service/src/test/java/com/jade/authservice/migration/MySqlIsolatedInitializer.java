package com.jade.authservice.migration;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Wires a Spring test context to a fresh scratch database of the owned container and verifies the
 * effective datasource BEFORE any bean (Flyway, Hibernate, DataSource) exists. Every datasource and
 * migration property is set explicitly so ambient MYSQL_* / SPRING_* environment values cannot win.
 */
public class MySqlIsolatedInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext ctx) {
        String db = OwnedMySqlContainer.newDatabase();
        String url = OwnedMySqlContainer.urlFor(db);
        TestPropertyValues.of(
                "spring.datasource.url=" + url,
                "spring.datasource.username=" + OwnedMySqlContainer.USER,
                "spring.datasource.password=" + OwnedMySqlContainer.password(),
                "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                "spring.flyway.enabled=true",
                "spring.flyway.url=" + url,
                "spring.flyway.user=" + OwnedMySqlContainer.USER,
                "spring.flyway.password=" + OwnedMySqlContainer.password(),
                "spring.flyway.clean-disabled=true",
                "spring.jpa.hibernate.ddl-auto=validate",
                "jwt.secret=test-only-synthetic-jwt-signing-key-not-for-deployment",
                "jwt.expiration-ms=3600000",
                "internal-auth.callers.order-service=test-only-synthetic-internal-key-order-service-0123456789abcdef",
                "internal-auth.callers.seller-service=test-only-synthetic-internal-key-seller-service-0123456789abcdef")
                .applyTo(ctx);

        var env = ctx.getEnvironment();
        MySqlTestGuard.verifyTarget(env.getProperty("spring.datasource.url"),
                env.getProperty("spring.datasource.username"), "localhost",
                OwnedMySqlContainer.get().getMappedPort(3306), OwnedMySqlContainer.USER);
        // Flyway must target exactly the same verified database as the datasource
        MySqlTestGuard.verifyTarget(env.getProperty("spring.flyway.url"),
                env.getProperty("spring.flyway.user"), "localhost",
                OwnedMySqlContainer.get().getMappedPort(3306), OwnedMySqlContainer.USER);
        if (!url.equals(env.getProperty("spring.flyway.url"))) {
            throw new IllegalStateException("MySQL test guard refused the configuration: flyway and datasource differ");
        }
        if (!"validate".equals(env.getProperty("spring.jpa.hibernate.ddl-auto"))) {
            throw new IllegalStateException("MySQL test guard refused the configuration: ddl-auto must be validate");
        }
        OwnedMySqlContainer.verifyBeforeMigration(env.getProperty("spring.datasource.url"),
                env.getProperty("spring.datasource.username"), db);
    }
}
