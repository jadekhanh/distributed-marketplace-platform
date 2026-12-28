package com.jade.notificationservice.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Fails startup early when a MySQL datasource is configured with a missing or
 * blank password. Runs before any DataSource or Flyway bean is created and
 * never logs the password. Non-MySQL datasources (for example the H2 test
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
            String password;
            try {
                password = environment.getProperty("spring.datasource.password");
            } catch (IllegalArgumentException e) {
                password = null;
            }
            if (password == null || password.isBlank()) {
                throw new IllegalStateException(
                        "spring.datasource.password (MYSQL_PASSWORD) must be set to a non-blank value; refusing to start");
            }
        };
    }
}
