package com.jade.inventoryservice.internal;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.jade.inventoryservice.exception.ProductOutOfStockException;
import com.jade.inventoryservice.exception.ResourceNotFoundException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.jade.inventoryservice.inventory.InventoryManagementService;
import com.jade.inventoryservice.inventory.InventoryValidationService;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller handles stock validation and inventory updates for
 * cart-service, catalog-service, and order-service via InventoryServiceClient
 */
@RestController
@RequestMapping("/internal/inventory")
public class InternalInventoryController {

    private final InventoryValidationService inventoryValidationService;
    private final InventoryManagementService inventoryManagementService;

    public InternalInventoryController(InventoryValidationService inventoryValidationService,
            InventoryManagementService inventoryManagementService) {
        this.inventoryValidationService = inventoryValidationService;
        this.inventoryManagementService = inventoryManagementService;
    }

    /** Without this both would reach the caller as 500, the same as inventory-service failing. */
    @ExceptionHandler(ProductOutOfStockException.class)
    public ResponseEntity<Void> notEnoughStock() {
        return ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Void> noStockRecord() {
        return ResponseEntity.notFound().build();
    }

    /**
     * Checks that enough stock exists before a cart change or order placement
     */
    @PostMapping("/validate")
    @PreAuthorize("hasAnyAuthority('SERVICE_order-service','SERVICE_cart-service')")
    public ResponseEntity<Void> validateStock(@RequestBody ValidateStockRequest request) {
        inventoryValidationService.validateAvailableStock(request.productId(), request.quantity());
        return ResponseEntity.noContent().build();
    }

    /**
     * Current sellable stock, the figure catalog-service shows to buyers and sellers
     */
    @PostMapping("/availability")
    @PreAuthorize("hasAuthority('SERVICE_catalog-service')")
    public AvailabilityResponse availability(@RequestBody AvailabilityRequest request) {
        return new AvailabilityResponse(inventoryManagementService.sellableQuantities(request.productIds()));
    }

    /**
     * Creates initial inventory rows when catalog-service adds a new product
     */
    @PostMapping
    @PreAuthorize("hasAuthority('SERVICE_catalog-service')")
    public ResponseEntity<Void> createInventory(@RequestBody CreateInventoryRequest request) {
        inventoryManagementService.createInventory(request.productId(), request.quantity());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    /**
     * Updates available quantity when a seller edits product stock in
     * catalog-service
     */
    @PutMapping("/{productId}")
    @PreAuthorize("hasAuthority('SERVICE_catalog-service')")
    public ResponseEntity<Void> updateAvailableQuantity(@PathVariable Long productId,
            @RequestBody UpdateQuantityRequest request) {
        inventoryManagementService.updateAvailableQuantity(productId, request.quantity());
        return ResponseEntity.noContent().build();
    }
}
