package com.jade.catalogservice.product;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.jade.catalogservice.client.InventoryServiceClient;

/**
 * inventory-service owns stock. catalog's {@code products.quantity} is only the figure the seller last listed, so
 * every quantity shown is read from inventory; it is never cached here.
 */
@Component
public class StockReader {

    private static final Logger log = LoggerFactory.getLogger(StockReader.class);

    private final InventoryServiceClient inventoryServiceClient;

    public StockReader(InventoryServiceClient inventoryServiceClient) {
        this.inventoryServiceClient = inventoryServiceClient;
    }

    /**
     * Quantities in the order of the products. If inventory-service cannot be reached, browsing keeps working with
     * the listed figure (possibly stale); ordering is still validated by inventory.
     */
    public List<Integer> sellableQuantities(List<Product> products) {
        Map<Long, Integer> live;
        try {
            live = inventoryServiceClient.getSellableQuantities(products.stream().map(Product::getId).toList());
        } catch (RuntimeException e) {
            log.warn("Stock lookup failed ({}); showing listed quantities", e.getClass().getSimpleName());
            live = Map.of();
        }
        Map<Long, Integer> quantities = live;
        return products.stream()
                .map(product -> quantities.getOrDefault(product.getId(), product.getQuantity()))
                .toList();
    }
}
