-- Object key of an image this application uploaded. NULL for external URLs and for all earlier rows.
-- Additive and nullable, so the previous release runs unchanged against this schema.
ALTER TABLE product_images ADD COLUMN object_key VARCHAR(255) NULL;
ALTER TABLE product_images ADD CONSTRAINT uk_product_images_object_key UNIQUE (object_key);
