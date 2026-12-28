package com.jade.marketplace.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * order-service must not activate the dev profile by default or enable verbose SQL logging;
 * development-only behaviour is still available by activating the dev profile explicitly.
 */
class ProfileConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer());

    @Test
    void defaultStartupHasNoActiveProfileAndNoVerboseSql() {
        runner.run(ctx -> {
            var env = ctx.getEnvironment();
            assertArrayEquals(new String[0], env.getActiveProfiles());
            assertNotEquals("true", env.getProperty("spring.jpa.show-sql"));
            assertNotEquals("true", env.getProperty("spring.jpa.properties.hibernate.format_sql"));
            assertEquals(null, env.getProperty("logging.level.org.hibernate.SQL"));
        });
    }

    @Test
    void devProfileCanStillBeEnabledExplicitly() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withSystemProperties("spring.profiles.active=dev")
                .run(ctx -> {
                    var env = ctx.getEnvironment();
                    assertArrayEquals(new String[] { "dev" }, env.getActiveProfiles());
                    assertEquals("true", env.getProperty("spring.jpa.show-sql"));
                    assertEquals("DEBUG", env.getProperty("logging.level.org.hibernate.SQL"));
                });
    }
}
