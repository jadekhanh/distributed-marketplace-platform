-- Bumped when the buyer sets an item's quantity or a checkout takes units from it (see OrderPlacedConsumer).
ALTER TABLE cart_items ADD COLUMN revision BIGINT NOT NULL DEFAULT 0;
