CREATE TABLE processed_kafka_events (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    consumer_group VARCHAR(255) NOT NULL,
    event_key VARCHAR(512) NOT NULL,
    processed_at DATETIME NOT NULL,
    CONSTRAINT uk_processed_kafka_events UNIQUE (consumer_group, event_key)
);
