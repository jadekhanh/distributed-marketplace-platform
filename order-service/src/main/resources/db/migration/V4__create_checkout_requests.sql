-- One row per checkout attempt a buyer has made. The primary key serializes concurrent requests with the same key.
-- ascii_bin: keys that differ only in case are different keys.
CREATE TABLE checkout_requests (
    buyer_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    order_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (buyer_id, idempotency_key)
);

-- for the stuck-order scan
CREATE INDEX idx_orders_status_created_at ON orders (status, created_at);
