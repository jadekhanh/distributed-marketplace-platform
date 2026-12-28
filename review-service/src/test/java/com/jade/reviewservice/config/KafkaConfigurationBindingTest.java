package com.jade.reviewservice.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * Loads the packaged application.yml and checks that the Kafka settings are bound to spring.kafka.*
 * (they used to be nested under management.* and silently ignored, leaving the producer on
 * localhost:9092 with default serializers).
 */
class KafkaConfigurationBindingTest {

    @Configuration
    @EnableConfigurationProperties(KafkaProperties.class)
    static class Cfg {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Cfg.class);

    @Test
    void bootstrapServersAndSerializersAreBoundFromApplicationYml() {
        runner.withPropertyValues("KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:12345").run(ctx -> {
            KafkaProperties kp = ctx.getBean(KafkaProperties.class);
            assertEquals(java.util.List.of("127.0.0.1:12345"), kp.getBootstrapServers());
            assertEquals(JsonSerializer.class, kp.getProducer().getValueSerializer());
            assertEquals(org.apache.kafka.common.serialization.StringSerializer.class, kp.getProducer().getKeySerializer());
            assertEquals("earliest", kp.getConsumer().getAutoOffsetReset());
        });
    }

    @Test
    void defaultBootstrapComesFromTheYmlDefaultNotFromSpringBootsFallback() {
        runner.run(ctx -> assertEquals(java.util.List.of("localhost:9092"), ctx.getBean(KafkaProperties.class).getBootstrapServers()));
    }

    @Test
    void kafkaSettingsAreNotNestedUnderManagement() {
        runner.run(ctx -> {
            var env = ctx.getEnvironment();
            assertEquals(null, env.getProperty("management.kafka.bootstrap-servers"));
            assertEquals(JsonSerializer.class.getName(), env.getProperty("spring.kafka.producer.value-serializer"));
        });
    }
}
