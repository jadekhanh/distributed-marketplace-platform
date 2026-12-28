package com.jade.notificationservice.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Fails startup early when a MySQL datasource is configured with a missing or
 * blank username or password, or when a separate Flyway account is configured
 * without a password. Runs before any DataSource or Flyway bean is created and
 * never logs a credential. Non-MySQL datasources (for example the H2 test
 * profile with an intentionally empty password) are not checked.
 */
@Configuration
public class DatabaseCredentialsValidator {

    @Bean
    static BeanFactoryPostProcessor databasePasswordValidator(Environment environment) {
        return beanFactory -> {
            String url = environment.getProperty("spring.datasource.url", "");
            if (!url.startsWith("jdbc:mysql:")) {
                return;
            }
            require(environment, "spring.datasource.username", "MYSQL_USER");
            require(environment, "spring.datasource.password", "MYSQL_PASSWORD");
            // Flyway may use its own (DDL-capable) account; when it does, both parts must be present.
            if (isSet(environment, "spring.flyway.user") || isSet(environment, "spring.flyway.password")) {
                require(environment, "spring.flyway.user", "MYSQL_MIGRATION_USER");
                require(environment, "spring.flyway.password", "MYSQL_MIGRATION_PASSWORD");
            }
            // Deployment configurations (Compose, Kubernetes) set MYSQL_REQUIRE_MIGRATION_ACCOUNT=true so the
            // runtime-account fallback can never silently take over schema changes.
            if (Boolean.parseBoolean(String.valueOf(environment.getProperty("MYSQL_REQUIRE_MIGRATION_ACCOUNT", "false")).trim())) {
                requireExplicit(environment, "MYSQL_MIGRATION_USER");
                requireExplicit(environment, "MYSQL_MIGRATION_PASSWORD");
                if (java.util.Objects.equals(environment.getProperty("MYSQL_MIGRATION_USER"),
                        environment.getProperty("spring.datasource.username"))) {
                    throw new IllegalStateException(
                            "MYSQL_MIGRATION_USER must differ from the runtime account MYSQL_USER; refusing to start");
                }
            }
        };
    }

    private static String value(Environment environment, String key) {
        try {
            return environment.getProperty(key);
        } catch (IllegalArgumentException e) {
            return null; // unresolvable placeholder
        }
    }

    private static boolean isSet(Environment environment, String key) {
        String v = value(environment, key);
        return v != null && !v.isBlank();
    }

    private static void requireExplicit(Environment environment, String variable) {
        String v = environment.getProperty(variable);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException(variable
                    + " must be set explicitly when MYSQL_REQUIRE_MIGRATION_ACCOUNT=true; refusing to start");
        }
    }

    private static void require(Environment environment, String key, String variable) {
        if (!isSet(environment, key)) {
            throw new IllegalStateException(
                    key + " (" + variable + ") must be set to a non-blank value; refusing to start");
        }
    }
}
