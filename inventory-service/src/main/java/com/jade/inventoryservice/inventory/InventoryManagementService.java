package com.jade.inventoryservice.inventory;

import java.time.LocalDateTime;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.inventoryservice.exception.ResourceNotFoundException;

import jakarta.transaction.Transactional;

@Service
public class InventoryManagementService {

    private final InventoryRepository inventoryRepository;

    public InventoryManagementService(InventoryRepository inventoryRepository) {
        this.inventoryRepository = inventoryRepository;
    }

    /**
     * Creates an inventory row when a new product is added in catalog-service
     */
    @Transactional
    public Inventory createInventory(@NonNull Long productId, Integer quantity) {
        if (quantity == null || quantity < 0) {
            throw new IllegalArgumentException("Quantity must be zero or greater");
        }

        Inventory inventory = new Inventory();
        inventory.setProductId(productId);
        inventory.setAvailableQuantity(quantity);
        inventory.setReservedQuantity(0);
        inventory.setUpdatedAt(LocalDateTime.now());
        return inventoryRepository.save(inventory);
    }

    /**
     * Updates available stock when a seller changes product quantity in
     * catalog-service
     */
    @Transactional
    public Inventory updateAvailableQuantity(@NonNull Long productId, Integer quantity) {
        Inventory inventory = inventoryRepository.findByProductId(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));

        if (quantity == null || quantity < 0) {
            throw new IllegalArgumentException("Quantity must be zero or greater");
        }

        inventory.setAvailableQuantity(quantity);
        inventory.setUpdatedAt(LocalDateTime.now());
        return inventoryRepository.save(inventory);
    }
}
