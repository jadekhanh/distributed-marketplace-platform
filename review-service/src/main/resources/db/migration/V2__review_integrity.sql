-- One review per user and product, rated 1 to 5. Rows that would break this are moved aside, not destroyed: for
-- duplicates the newest stays.
CREATE TABLE removed_reviews (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    rating INT NOT NULL,
    comment VARCHAR(2000),
    created_at DATETIME NOT NULL,
    reason VARCHAR(32) NOT NULL
);

INSERT INTO removed_reviews (id, user_id, product_id, rating, comment, created_at, reason)
SELECT id, user_id, product_id, rating, comment, created_at, 'RATING_OUT_OF_RANGE'
FROM reviews WHERE rating < 1 OR rating > 5;

DELETE FROM reviews WHERE rating < 1 OR rating > 5;

INSERT INTO removed_reviews (id, user_id, product_id, rating, comment, created_at, reason)
SELECT r.id, r.user_id, r.product_id, r.rating, r.comment, r.created_at, 'DUPLICATE'
FROM reviews r
WHERE EXISTS (SELECT 1 FROM reviews newer
              WHERE newer.user_id = r.user_id AND newer.product_id = r.product_id AND newer.id > r.id);

DELETE FROM reviews WHERE id IN (SELECT id FROM removed_reviews);

ALTER TABLE reviews ADD CONSTRAINT uk_reviews_user_product UNIQUE (user_id, product_id);
ALTER TABLE reviews ADD CONSTRAINT ck_reviews_rating CHECK (rating BETWEEN 1 AND 5);
