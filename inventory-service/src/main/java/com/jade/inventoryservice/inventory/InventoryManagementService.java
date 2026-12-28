package com.jade.inventoryservice.inventory;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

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
        // locked: an unlocked read-modify-write would overwrite a reservation made in between
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Inventory not found for product id: " + productId));

        if (quantity == null || quantity < 0) {
            throw new IllegalArgumentException("Quantity must be zero or greater");
        }

        if (quantity < inventory.getReservedQuantity()) {
            // confirming those checkouts would otherwise drive stock below zero
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Quantity is below the " + inventory.getReservedQuantity() + " units reserved by checkouts");
        }

        inventory.setAvailableQuantity(quantity);
        inventory.setUpdatedAt(LocalDateTime.now());
        return inventoryRepository.save(inventory);
    }

    /** Units a buyer can still order (stock minus reservations) per product; 0 when there is no record. */
    public Map<Long, Integer> sellableQuantities(List<Long> productIds) {
        Map<Long, Integer> quantities = new LinkedHashMap<>();
        productIds.forEach(id -> quantities.put(id, 0));
        inventoryRepository.findByProductIdIn(productIds).forEach(inventory -> quantities.put(
                inventory.getProductId(),
                Math.max(0, inventory.getAvailableQuantity() - inventory.getReservedQuantity())));
        return quantities;
    }
}
