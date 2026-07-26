package com.jade.inventoryservice.inventory;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.inventoryservice.exception.ProductOutOfStockException;
import com.jade.inventoryservice.exception.ResourceNotFoundException;

@Service
public class InventoryValidationService {

    private final InventoryRepository inventoryRepository;

    public InventoryValidationService(InventoryRepository inventoryRepository) {
        this.inventoryRepository = inventoryRepository;
    }

    /**
     * Checks that enough stock exists before cart or checkout operations proceed
     */
    public void validateAvailableStock(@NonNull Long productId, Integer quantity) {
        Inventory inventory = inventoryRepository.findByProductId(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));
        if (!inventory.canReserve(quantity)) {
            throw new ProductOutOfStockException("Not enough inventory for product id: " + productId);
        }
    }
}
