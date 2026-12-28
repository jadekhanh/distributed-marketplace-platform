package com.jade.marketplace.shared.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Keeps Compose topic provisioning (scripts/kafka/topics.txt) and the Java constants in step. */
class KafkaTopicProvisioningConsistencyTest {

    private static final Path TOPICS_FILE = Path.of("..", "scripts", "kafka", "topics.txt");

    @Test
    void topicsFileListsExactlyTheJavaTopicsWithTheSamePartitionsAndReplication() throws Exception {
        List<String> names = new ArrayList<>();
        for (String line : Files.readAllLines(TOPICS_FILE)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.trim().split("\\s+");
            assertThat(f).as("line: %s", line).hasSize(3);
            assertThat(Integer.parseInt(f[1])).as(f[0] + " partitions").isEqualTo(KafkaTopics.PARTITIONS);
            assertThat(Short.parseShort(f[2])).as(f[0] + " replication").isEqualTo(KafkaTopics.REPLICATION_FACTOR);
            names.add(f[0]);
        }
        assertThat(names).containsExactlyInAnyOrderElementsOf(KafkaTopics.ALL);
        assertThat(names).doesNotHaveDuplicates();
    }

    @Test
    void everyTopicConstantIsInTheAllList() throws Exception {
        List<String> declared = new ArrayList<>();
        for (var field : KafkaTopics.class.getFields()) {
            if (field.getType() == String.class) {
                declared.add((String) field.get(null));
            }
        }
        assertThat(KafkaTopics.ALL).containsExactlyInAnyOrderElementsOf(declared);
    }
}
