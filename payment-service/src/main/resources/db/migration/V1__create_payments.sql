CREATE TABLE payments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL UNIQUE,
    total_amount DECIMAL(10, 2) NOT NULL,
    status VARCHAR(50) NOT NULL,
    transaction_id VARCHAR(255) UNIQUE,
    refund_transaction_id VARCHAR(255) UNIQUE,
    created_at DATETIME NOT NULL,
    completed_at DATETIME,
    refunded_at DATETIME,
    failed_at DATETIME
);
