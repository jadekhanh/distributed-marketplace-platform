CREATE TABLE outbox_events (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_id VARCHAR(36) NOT NULL,
    dedup_key VARCHAR(255) NOT NULL,
    topic VARCHAR(255) NOT NULL,
    message_key VARCHAR(255) NOT NULL,
    event_type VARCHAR(255) NOT NULL,
    payload TEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL,
    next_attempt_at DATETIME(6) NOT NULL,
    claimed_by VARCHAR(36) NULL,
    claimed_until DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    published_at DATETIME(6) NULL,
    CONSTRAINT uk_outbox_events_event_id UNIQUE (event_id),
    CONSTRAINT uk_outbox_events_dedup_key UNIQUE (dedup_key)
);

CREATE INDEX idx_outbox_events_pending ON outbox_events (status, next_attempt_at);

-- One row per order; locked by every inventory step of that order, so reserve, confirm, release and cancel serialize.
-- cancelled is a tombstone: a cancellation that arrives before the reservation must still win.
CREATE TABLE order_inventory_state (
    order_id BIGINT PRIMARY KEY,
    reservation_decided BOOLEAN NOT NULL,
    cancelled BOOLEAN NOT NULL,
    created_at DATETIME(6) NOT NULL
);
