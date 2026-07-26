CREATE TABLE seller_profiles (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL UNIQUE,
    store_name VARCHAR(255) NOT NULL UNIQUE,
    description VARCHAR(500) NOT NULL,
    created_at DATETIME NOT NULL
);
