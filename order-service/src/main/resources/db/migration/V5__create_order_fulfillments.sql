-- One row per seller in an order. Additive: nothing existing changes, and an earlier release ignores the table.
CREATE TABLE order_fulfillments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    seller_profile_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    shipped_at DATETIME(6) NULL,
    delivered_at DATETIME(6) NULL,
    CONSTRAINT uk_order_fulfillments_order_seller UNIQUE (order_id, seller_profile_id),
    CONSTRAINT fk_order_fulfillments_order FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE
);

-- Backfill from the order's status, the only history there is. A SHIPPED or DELIVERED order counts for every seller
-- in it, although until now any one of them could move it. When each seller acted is unknown, so the times stay
-- null. PENDING, PROCESSING, CONFIRMED and CANCELLED (including failed checkout) orders had nothing shipped.
INSERT INTO order_fulfillments (order_id, seller_profile_id, status)
SELECT DISTINCT i.order_id, i.seller_profile_id,
       CASE o.status WHEN 'SHIPPED' THEN 'SHIPPED' WHEN 'DELIVERED' THEN 'DELIVERED' ELSE 'PENDING' END
FROM order_items i
JOIN orders o ON o.id = i.order_id;
