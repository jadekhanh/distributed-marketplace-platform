package com.jade.marketplace.integration;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.core.annotation.AliasFor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;

/**
 * Applies the isolated, synthetic test configuration (Flyway off, test-only JWT
 * key, unreachable service URLs) to an order-service integration test and
 * installs {@link IsolatedTestEnvironmentGuard}. Every test class MUST supply its
 * own in-memory H2 database via
 * {@code properties = "spring.datasource.url=jdbc:h2:mem:<unique_name>"};
 * the guard refuses to start the context otherwise.
 *
 * Test properties outrank environment variables and system properties.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@ActiveProfiles("test")
@ContextConfiguration(initializers = IsolatedTestEnvironmentGuard.class)
@TestPropertySource(locations = "classpath:/order-service-test.properties")
public @interface IsolatedOrderTest {

    @AliasFor(annotation = TestPropertySource.class, attribute = "properties")
    String[] properties() default {};
}
