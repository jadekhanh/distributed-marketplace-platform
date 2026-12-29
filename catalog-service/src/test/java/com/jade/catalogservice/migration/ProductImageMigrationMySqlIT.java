package com.jade.catalogservice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductImage;
import com.jade.catalogservice.product.ProductRepository;

/**
 * V3 on real MySQL 8.4, over a database that already holds the previous release's rows. The application context
 * migrates it and Hibernate validates the entities against it. Owned throwaway container, random password.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ProductImageMigrationMySqlIT {

    private static final String PASSWORD = "syn-" + UUID.randomUUID();
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(
            DockerImageName.parse("mysql:8.4").asCompatibleSubstituteFor("mysql"))
            .withDatabaseName("catalog_it")
            .withPassword(PASSWORD)
            .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M");

    @DynamicPropertySource
    static void populatedPreviousSchema(DynamicPropertyRegistry registry) {
        MYSQL.start();
        flyway("classpath:db/migration").target("2").load().migrate();
        JdbcTemplate db = jdbc();
        db.update("INSERT INTO categories (id, name, description, created_at) VALUES (1, 'Plushies', 's', NOW())");
        db.update("INSERT INTO products (id, seller_id, category_id, name, description, price, quantity, created_at) "
                + "VALUES (1, 5, 1, 'Historical', 's', 9.99, 3, NOW())");
        db.update("INSERT INTO product_images (id, product_id, url) VALUES (1, 1, 'https://images.example.test/old.png')");

        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "root");
        registry.add("spring.datasource.password", () -> PASSWORD);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> "root");
        registry.add("spring.flyway.password", () -> PASSWORD);
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Autowired ProductRepository products;
    @Autowired TestEntityManager entities;

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway(String location) {
        return Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", PASSWORD).locations(location);
    }

    private static JdbcTemplate jdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", PASSWORD));
    }

    @Test
    void existingImagesSurviveAndHaveNoObjectKey() {
        Product product = products.findByIdWithDetails(1L).orElseThrow();

        assertThat(product.getImages()).singleElement().satisfies(image -> {
            assertThat(image.getUrl()).isEqualTo("https://images.example.test/old.png");
            assertThat(image.getObjectKey()).isNull();
        });
    }

    @Test
    void anUploadedImagesKeyIsStoredAndUnique() {
        Product product = products.findByIdWithDetails(1L).orElseThrow();
        product.addImage(ProductImage.managed(product, "https://bucket.example.test/k1", "deployment/products/1/k1"));
        entities.flush();
        entities.clear();

        assertThat(products.findByIdWithDetails(1L).orElseThrow().getImages())
                .extracting(ProductImage::getObjectKey).containsExactlyInAnyOrder(null, "deployment/products/1/k1");
        Product again = products.findById(1L).orElseThrow();
        again.addImage(ProductImage.managed(again, "https://bucket.example.test/k2", "deployment/products/1/k1"));
        assertThatThrownBy(() -> products.saveAndFlush(again)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void thePreviousReleaseAcceptsTheNewSchema(@TempDir Path previous) throws IOException {
        for (String script : new String[] { "V1__create_catalog.sql", "V2__create_processed_kafka_events.sql" }) {
            try (var in = getClass().getResourceAsStream("/db/migration/" + script)) {
                Files.copy(in, previous.resolve(script));
            }
        }
        Flyway old = flyway("filesystem:" + previous).load();

        old.validate(); // the newer applied migration is "future" to it, which Flyway ignores by default
        assertThat(old.migrate().migrationsExecuted).isZero();
        // its inserts name no object_key
        String url = "https://images.example.test/" + UUID.randomUUID();
        assertThat(jdbc().update("INSERT INTO product_images (product_id, url) VALUES (1, ?)", url)).isEqualTo(1);
        jdbc().update("DELETE FROM product_images WHERE url = ?", url); // committed outside the test transaction
    }

    @Test
    void aFreshDatabaseReachesTheSameVersion() {
        jdbc().execute("CREATE DATABASE catalog_fresh");
        var result = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl().replace("/catalog_it", "/catalog_fresh"), "root", PASSWORD)
                .locations("classpath:db/migration").load().migrate();

        assertThat(result.migrationsExecuted).isEqualTo(3);
    }
}
