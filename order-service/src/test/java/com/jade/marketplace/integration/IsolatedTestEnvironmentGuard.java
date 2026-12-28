package com.jade.marketplace.integration;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

/**
 * Safety guard for order-service integration tests.
 *
 * Two enforcement points, both before any client can reach infrastructure:
 * <ul>
 * <li>{@link #initialize}: database, Flyway, JWT and service-URL checks run as an
 * ApplicationContextInitializer, i.e. before any bean (DataSource, Hibernate,
 * Flyway) exists.</li>
 * <li>Kafka checks run as a BeanFactoryPostProcessor. By then every
 * ContextCustomizer (including @EmbeddedKafka, which starts the broker) has run,
 * and no Kafka producer, consumer or admin client has been created yet.</li>
 * </ul>
 * Only property NAMES are ever reported, never values.
 */
public class IsolatedTestEnvironmentGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private static final Pattern H2_IN_MEMORY = Pattern.compile("^jdbc:h2:mem:[A-Za-z0-9_]+((;[A-Za-z_]+=[A-Za-z0-9_-]+)*)$");

    /** Harmless H2 options; anything else (INIT, RUNSCRIPT, TRACE_*, AUTO_SERVER, ...) is rejected. */
    private static final Set<String> ALLOWED_H2_OPTIONS = Set.of("MODE", "DB_CLOSE_DELAY", "DATABASE_TO_LOWER",
            "CASE_INSENSITIVE_IDENTIFIERS");

    static final String SYNTHETIC_JWT_PREFIX = "test-only-synthetic-";
    static final String UNREACHABLE_SERVICE_URL = "http://localhost:1";
    static final String KAFKA_AUTOCONFIG = "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration";

    private static final List<String> SERVICE_URL_KEYS = List.of(
            "services.cart-service.url", "services.inventory-service.url", "services.seller-service.url",
            "services.notification-service.url", "services.payment-service.url", "services.auth-service.url");

    private static final List<String> KAFKA_BOOTSTRAP_KEYS = List.of(
            "spring.kafka.bootstrap-servers", "spring.kafka.producer.bootstrap-servers",
            "spring.kafka.consumer.bootstrap-servers", "spring.kafka.admin.bootstrap-servers");

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        Environment env = context.getEnvironment();
        validateStatic(env);
        context.addBeanFactoryPostProcessor(beanFactory -> validateKafka(env));
    }

    /** Database, Flyway, JWT and outbound service URL checks. */
    public static void validateStatic(Environment env) {
        requireIsolatedH2Url(env.getProperty("spring.datasource.url", ""), "spring.datasource.url");
        if (!"false".equalsIgnoreCase(env.getProperty("spring.flyway.enabled", "true"))) {
            throw refuse("spring.flyway.enabled must be false");
        }
        String secret = env.getProperty("jwt.secret", "");
        if (!secret.startsWith(SYNTHETIC_JWT_PREFIX) || secret.length() < 32) {
            throw refuse("jwt.secret must be the synthetic test-only key");
        }
        for (String key : SERVICE_URL_KEYS) {
            if (!UNREACHABLE_SERVICE_URL.equals(env.getProperty(key))) {
                throw refuse(key + " must be the unreachable placeholder URL");
            }
        }
    }

    /**
     * Kafka clients may only use this test's own embedded broker, or Kafka must be
     * disabled by excluding KafkaAutoConfiguration.
     */
    public static void validateKafka(Environment env) {
        if (env.getProperty("spring.autoconfigure.exclude", "").contains(KAFKA_AUTOCONFIG)) {
            return; // no Kafka clients are created in this context
        }
        String embedded = env.getProperty("spring.embedded.kafka.brokers", "");
        if (embedded.isBlank()) {
            throw refuse("no embedded Kafka broker is running (spring.embedded.kafka.brokers is unset)");
        }
        for (String key : KAFKA_BOOTSTRAP_KEYS) {
            String value;
            try {
                value = env.getProperty(key);
            } catch (IllegalArgumentException unresolvable) {
                throw refuse(key + " cannot be resolved to the embedded broker address");
            }
            // the global key is mandatory; the client-specific keys must match when present
            if (value == null ? key.equals("spring.kafka.bootstrap-servers") : !value.equals(embedded)) {
                throw refuse(key + " must equal the embedded broker address");
            }
        }
    }

    /** Throws unless the URL is an in-memory H2 URL with only harmless options. */
    public static void requireIsolatedH2Url(String url, String propertyName) {
        if (url == null || !H2_IN_MEMORY.matcher(url).matches()) {
            throw refuse(propertyName + " must be an in-memory H2 database (jdbc:h2:mem:<name>)");
        }
        String[] parts = url.split(";");
        for (int i = 1; i < parts.length; i++) {
            String option = parts[i].substring(0, parts[i].indexOf('=')).toUpperCase(Locale.ROOT);
            if (!ALLOWED_H2_OPTIONS.contains(option)) {
                throw refuse(propertyName + " contains a JDBC option that is not allowed");
            }
        }
    }

    private static IllegalStateException refuse(String reason) {
        return new IllegalStateException("Refusing to start integration test context: " + reason);
    }
}
