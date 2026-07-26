package com.jade.inventoryservice.catalog;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

@Service
public class ProductQuantitySync {

    private final JdbcTemplate jdbcTemplate;

    public ProductQuantitySync(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void syncQuantity(@NonNull Long productId, @NonNull Integer availableQuantity) {
        jdbcTemplate.update("UPDATE products SET quantity = ? WHERE id = ?", availableQuantity, productId);
    }
}
