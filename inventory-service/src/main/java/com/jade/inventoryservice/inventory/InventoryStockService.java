package com.jade.inventoryservice.inventory;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.inventoryservice.exception.ProductOutOfStockException;
import com.jade.inventoryservice.exception.ResourceNotFoundException;

import jakarta.transaction.Transactional;

@Service
public class InventoryStockService {

    private final InventoryRepository inventoryRepository;

    public InventoryStockService(InventoryRepository inventoryRepository) {
        this.inventoryRepository = inventoryRepository;
    }

    /**
     * Locks inventory and moves available stock into reserved stock for checkout
     */
    @Transactional
    public Inventory reserveStock(@NonNull Long productId, Integer quantity) {
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));

        if (quantity == null || quantity <= 0) {
            throw new IllegalArgumentException("Quantity must be greater than 0");
        }

        if (!inventory.canReserve(quantity)) {
            throw new ProductOutOfStockException("Not enough inventory for product id: " + productId);
        }

        inventory.makeReservation(quantity);
        return inventoryRepository.save(inventory);
    }

    /**
     * Converts reserved stock into a confirmed sale after payment succeeds
     */
    @Transactional
    public Inventory confirmReservation(@NonNull Long productId, Integer quantity) {
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));

        inventory.confirmReservation(quantity);
        return inventoryRepository.save(inventory);
    }

    /**
     * Puts units of an already confirmed sale back into stock
     */
    @Transactional
    public Inventory restock(@NonNull Long productId, Integer quantity) {
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));

        inventory.restock(quantity);
        return inventoryRepository.save(inventory);
    }

    /**
     * Returns reserved stock back to available stock when checkout fails or is
     * cancelled
     */
    @Transactional
    public Inventory releaseReservation(@NonNull Long productId, Integer quantity) {
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));

        inventory.releaseReservation(quantity);
        return inventoryRepository.save(inventory);
    }
}
