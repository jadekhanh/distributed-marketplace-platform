package com.jade.authservice.migration;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;

/**
 * Test-owned Redis and Kafka sidecars for executable-JAR validation. Same rules as the MySQL
 * container: never reused, no mounts, loopback-only publishing, memory capped, stopped by a
 * shutdown hook (Ryuk is the backstop). Started lazily, only when a service needs them.
 */
final class OwnedSidecars {

    private static GenericContainer<?> redis;
    private static KafkaContainer kafka;

    private OwnedSidecars() {
    }

    static synchronized GenericContainer<?> redis() {
        if (redis == null) {
            GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse("redis:7"))
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--save", "", "--appendonly", "no", "--maxmemory", "64mb")
                    .withReuse(false)
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                            .withMemory(128L * 1024 * 1024).withMemorySwap(128L * 1024 * 1024)
                            .withPublishAllPorts(false)
                            .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), new ExposedPort(6379))));
            c.start();
            Runtime.getRuntime().addShutdownHook(new Thread(c::stop, "owned-redis-stop"));
            redis = c;
        }
        return redis;
    }

    static synchronized KafkaContainer kafka() {
        if (kafka == null) {
            KafkaContainer c = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
                    .withEnv("KAFKA_HEAP_OPTS", "-Xmx256m -Xms128m")
                    .withReuse(false)
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                            .withMemory(768L * 1024 * 1024).withMemorySwap(768L * 1024 * 1024)
                            .withPublishAllPorts(false)
                            .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), new ExposedPort(9092))));
            c.start();
            Runtime.getRuntime().addShutdownHook(new Thread(c::stop, "owned-kafka-stop"));
            kafka = c;
        }
        return kafka;
    }
}
