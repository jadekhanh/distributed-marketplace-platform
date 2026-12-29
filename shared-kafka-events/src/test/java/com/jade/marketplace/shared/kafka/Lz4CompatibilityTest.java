package com.jade.marketplace.shared.kafka;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.apache.kafka.common.compress.Compression;
import org.apache.kafka.common.record.MemoryRecords;
import org.apache.kafka.common.record.Record;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;

/**
 * lz4-java is overridden above the version kafka-clients declares (root pom). The services do not configure
 * compression, but a consumer must still be able to read an lz4 batch: this runs Kafka's own lz4 path.
 */
class Lz4CompatibilityTest {

    @Test
    void kafkaWritesAndReadsAnLz4Batch() {
        byte[] value = "synthetic-event ".repeat(500).getBytes(StandardCharsets.UTF_8);
        var builder = MemoryRecords.builder(ByteBuffer.allocate(32_768), Compression.lz4().build(),
                TimestampType.CREATE_TIME, 0L);
        builder.append(0L, "key".getBytes(StandardCharsets.UTF_8), value);
        MemoryRecords records = builder.build();

        int count = 0;
        for (Record record : records.records()) {
            byte[] read = new byte[record.valueSize()];
            record.value().get(read);
            assertArrayEquals(value, read);
            count++;
        }
        assertEquals(1, count);
        assertEquals(true, records.sizeInBytes() < value.length, "the batch is compressed");
    }
}
