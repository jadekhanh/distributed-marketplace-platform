package com.jade.marketplace.integration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Pure unit tests of {@link IsolatedTestEnvironmentGuard}. They use in-memory
 * environments only: no Spring application context, DataSource, Kafka client or
 * network connection is created. All values are synthetic; the "marker" strings
 * are used to prove they never leak into error messages.
 */
class IsolatedTestEnvironmentGuardTest {

    private static final String EMBEDDED = "127.0.0.1:65000";

    /** A fully valid, isolated configuration. */
    private static MockEnvironment valid() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:h2:mem:guard_unit_test")
                .withProperty("spring.flyway.enabled", "false")
                .withProperty("jwt.secret", "test-only-synthetic-jwt-signing-key-for-unit-tests")
                .withProperty("spring.embedded.kafka.brokers", EMBEDDED)
                .withProperty("spring.kafka.bootstrap-servers", EMBEDDED);
        for (String service : new String[] { "cart", "inventory", "seller", "notification", "payment", "auth" }) {
            env.setProperty("services." + service + "-service.url", "http://localhost:1");
        }
        return env;
    }

    /** Asserts the guard rejects, with a meaningful message that leaks none of the supplied values. */
    private static void assertRejected(Environment env, String expectedPropertyName) {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> {
            IsolatedTestEnvironmentGuard.validateStatic(env);
            IsolatedTestEnvironmentGuard.validateKafka(env);
        });
        assertTrue(e.getMessage().startsWith("Refusing to start integration test context"), e.getMessage());
        assertTrue(e.getMessage().contains(expectedPropertyName),
                "message should name " + expectedPropertyName + " but was: " + e.getMessage());
        for (String leaked : new String[] { "marker", "localhost:18", "hostile", "synthetic-db", "65000" }) {
            assertFalse(e.getMessage().contains(leaked), "message must not echo configured values");
        }
    }

    // ---- accepted ----

    @Test
    void validIsolatedConfigurationIsAccepted() {
        assertDoesNotThrow(() -> {
            IsolatedTestEnvironmentGuard.validateStatic(valid());
            IsolatedTestEnvironmentGuard.validateKafka(valid());
        });
    }

    @Test
    void harmlessH2OptionsAreAccepted() {
        assertDoesNotThrow(() -> IsolatedTestEnvironmentGuard.validateStatic(
                valid().withProperty("spring.datasource.url", "jdbc:h2:mem:guard_unit_test;MODE=MySQL;DB_CLOSE_DELAY=-1")));
    }

    // ---- datasource ----

    @Test
    void mysqlUrlIsRejected() {
        assertRejected(valid().withProperty("spring.datasource.url",
                "jdbc:mysql://synthetic-db-marker.invalid:3306/marker_schema"), "spring.datasource.url");
    }

    @Test
    void missingUrlIsRejected() {
        MockEnvironment env = valid();
        env.getPropertySources().remove("mockProperties");
        env.setProperty("jwt.secret", "test-only-synthetic-jwt-signing-key-for-unit-tests");
        assertRejected(env, "spring.datasource.url");
    }

    @Test
    void blankUrlIsRejected() {
        assertRejected(valid().withProperty("spring.datasource.url", "   "), "spring.datasource.url");
    }

    @Test
    void fileBackedAndRemoteH2UrlsAreRejected() {
        for (String url : new String[] { "jdbc:h2:file:/tmp/marker_db", "jdbc:h2:~/marker_db",
                "jdbc:h2:tcp://localhost:1/marker_db", "jdbc:h2:mem:", "jdbc:h2:mem:bad-name!" }) {
            assertRejected(valid().withProperty("spring.datasource.url", url), "spring.datasource.url");
        }
    }

    @Test
    void dangerousJdbcOptionsAreRejected() {
        for (String url : new String[] {
                "jdbc:h2:mem:marker_db;INIT=RUNSCRIPT FROM 'http://marker.invalid/x.sql'",
                "jdbc:h2:mem:marker_db;INIT=CREATE ALIAS marker",
                "jdbc:h2:mem:marker_db;AUTO_SERVER=TRUE",
                "jdbc:h2:mem:marker_db;TRACE_LEVEL_FILE=3",
                "jdbc:h2:mem:marker_db;MODE=MySQL;INIT=SELECT 1",
                "jdbc:h2:mem:marker_db;IFEXISTS=FALSE" }) {
            assertRejected(valid().withProperty("spring.datasource.url", url), "spring.datasource.url");
        }
    }

    @Test
    void enabledOrUnsetFlywayIsRejected() {
        assertRejected(valid().withProperty("spring.flyway.enabled", "true"), "spring.flyway.enabled");
        MockEnvironment unset = new MockEnvironment();
        valid().getPropertySources().forEach(unset.getPropertySources()::addLast);
        unset.getPropertySources().stream().filter(s -> s instanceof MapPropertySource)
                .forEach(s -> ((Map<String, Object>) ((MapPropertySource) s).getSource()).remove("spring.flyway.enabled"));
        assertRejected(unset, "spring.flyway.enabled");
    }

    // ---- JWT ----

    @Test
    void missingBlankOrNonSyntheticJwtIsRejected() {
        assertRejected(valid().withProperty("jwt.secret", ""), "jwt.secret");
        assertRejected(valid().withProperty("jwt.secret", "hostile-real-looking-secret-value-0123456789"), "jwt.secret");
        assertRejected(valid().withProperty("jwt.secret", "test-only-synthetic-"), "jwt.secret");
        MockEnvironment missing = valid();
        ((Map<String, Object>) ((MapPropertySource) missing.getPropertySources().get("mockProperties")).getSource())
                .remove("jwt.secret");
        assertRejected(missing, "jwt.secret");
    }

    // ---- outbound service URLs ----

    @Test
    void unexpectedServiceUrlsAreRejected() {
        assertRejected(valid().withProperty("services.inventory-service.url", "http://localhost:18081"),
                "services.inventory-service.url");
        assertRejected(valid().withProperty("services.payment-service.url", "http://hostile.invalid:8082"),
                "services.payment-service.url");
        MockEnvironment missing = valid();
        ((Map<String, Object>) ((MapPropertySource) missing.getPropertySources().get("mockProperties")).getSource())
                .remove("services.auth-service.url");
        assertRejected(missing, "services.auth-service.url");
    }

    // ---- Kafka ----

    @Test
    void kafkaBootstrapDifferentFromEmbeddedBrokerIsRejected() {
        assertRejected(valid().withProperty("spring.kafka.bootstrap-servers", "localhost:18092"),
                "spring.kafka.bootstrap-servers");
    }

    @Test
    void clientSpecificKafkaOverridesAreRejected() {
        for (String key : new String[] { "spring.kafka.producer.bootstrap-servers",
                "spring.kafka.consumer.bootstrap-servers", "spring.kafka.admin.bootstrap-servers" }) {
            assertRejected(valid().withProperty(key, "localhost:18092"), key);
        }
    }

    @Test
    void kafkaWithoutEmbeddedBrokerIsRejectedUnlessKafkaIsExcluded() {
        MockEnvironment noBroker = new MockEnvironment().withProperty("spring.kafka.bootstrap-servers", "localhost:9092");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> IsolatedTestEnvironmentGuard.validateKafka(noBroker));
        assertTrue(e.getMessage().contains("spring.embedded.kafka.brokers"));
        assertFalse(e.getMessage().contains("9092"), "message must not echo configured values");

        assertDoesNotThrow(() -> IsolatedTestEnvironmentGuard.validateKafka(new MockEnvironment()
                .withProperty("spring.autoconfigure.exclude", IsolatedTestEnvironmentGuard.KAFKA_AUTOCONFIG)));
    }

    @Test
    void unresolvableBootstrapPlaceholderIsRejectedNotSilentlyDefaulted() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.embedded.kafka.brokers", EMBEDDED)
                .withProperty("spring.kafka.bootstrap-servers", "${no.such.property}");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> IsolatedTestEnvironmentGuard.validateKafka(env));
        assertTrue(e.getMessage().contains("spring.kafka.bootstrap-servers"));
    }

    // ---- environment override precedence (real test properties file, hostile synthetic env) ----

    @Test
    void testPropertiesOutrankHostileEnvironmentVariablesAndSystemProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        // hostile, synthetic, loopback-only "OS environment"
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("SPRING_DATASOURCE_URL", "jdbc:mysql://localhost:1/hostile_marker",
                                "SPRING_FLYWAY_ENABLED", "true",
                                "JWT_SECRET", "hostile-real-looking-secret-value-0123456789",
                                "SERVICES_CART_SERVICE_URL", "http://localhost:18085",
                                "SERVICES_PAYMENT_SERVICE_URL", "http://localhost:18082",
                                "SPRING_KAFKA_BOOTSTRAP_SERVERS", "localhost:18092",
                                "SPRING_KAFKA_PRODUCER_BOOTSTRAP_SERVERS", "localhost:18092",
                                "SPRING_KAFKA_CONSUMER_BOOTSTRAP_SERVERS", "localhost:18092",
                                "SPRING_KAFKA_ADMIN_BOOTSTRAP_SERVERS", "localhost:18092",
                                "KAFKA_BOOTSTRAP_SERVERS", "localhost:18092")));
        // control: with only the hostile environment, the guard refuses
        assertThrows(IllegalStateException.class, () -> IsolatedTestEnvironmentGuard.validateStatic(env));

        // emulate @TestPropertySource: the real test properties file plus the per-class datasource,
        // placed ahead of the environment; the embedded broker publishes its address as a system property
        env.getPropertySources().addFirst(new ResourcePropertySource("classpath:/order-service-test.properties"));
        env.getPropertySources().addFirst(new MapPropertySource("inlined",
                Map.of("spring.datasource.url", "jdbc:h2:mem:precedence_test")));
        env.getPropertySources().addFirst(new MapPropertySource("embeddedBroker",
                Map.of("spring.embedded.kafka.brokers", EMBEDDED)));

        assertDoesNotThrow(() -> {
            IsolatedTestEnvironmentGuard.validateStatic(env);
            IsolatedTestEnvironmentGuard.validateKafka(env);
        });
        assertTrue(env.getProperty("spring.datasource.url").startsWith("jdbc:h2:mem:"));
        assertEquals("false", env.getProperty("spring.flyway.enabled"));
        assertEquals(EMBEDDED, env.getProperty("spring.kafka.bootstrap-servers"));
        assertEquals(EMBEDDED, env.getProperty("spring.kafka.producer.bootstrap-servers"));
        assertEquals("http://localhost:1", env.getProperty("services.cart-service.url"));
        assertTrue(env.getProperty("jwt.secret").startsWith(IsolatedTestEnvironmentGuard.SYNTHETIC_JWT_PREFIX));
    }
}
