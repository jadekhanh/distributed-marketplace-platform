package com.jade.cartservice.internal;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;

import com.jade.cartservice.exception.ResourceNotFoundException;
import com.jade.internalauth.InternalAuthorization;
import org.springframework.security.access.prepost.PreAuthorize;
import java.math.BigDecimal;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;
import com.jade.cartservice.cart.CartService;
import com.jade.cartservice.client.CatalogServiceClient;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller lets order-service read and clear a buyer's cart at
 * checkout via CartServiceClient without going through the public cart GraphQL
 * API
 */
@RestController
@RequestMapping("/internal/carts")
public class InternalCartController {

    private final CartService cartService;
    private final CatalogServiceClient catalogServiceClient;

    public InternalCartController(CartService cartService, CatalogServiceClient catalogServiceClient) {
        this.cartService = cartService;
        this.catalogServiceClient = catalogServiceClient;
    }

    /**
     * Returns the current user's cart with product details and total for checkout
     */
    @GetMapping("/me")
    @PreAuthorize("hasAuthority('SERVICE_order-service')" + " and " + InternalAuthorization.END_USER)
    public CartResponse getMyCart() {
        Cart cart = cartService.getCartForCheckout();
        List<CartItemResponse> items = cart.getItems().stream()
                .map(item -> this.toItemResponse(item))
                .toList();
        // from the same rows and prices as the items, so a concurrent cart change cannot make them disagree
        BigDecimal total = items.stream()
                .map(item -> item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new CartResponse(items, total);
    }

    /**
     * Removes all items from the current user's cart after a successful order
     */
    @DeleteMapping("/me")
    @PreAuthorize("hasAuthority('SERVICE_order-service')" + " and " + InternalAuthorization.END_USER)
    public ResponseEntity<Void> clearMyCart() {
        cartService.removeAllFromCart();

        // Returns a 204 No Content (success, nothing to return) response with an empty
        // body
        return ResponseEntity.noContent().build();
    }

    /**
     * A cart holding a product that can no longer be bought cannot be checked out: 409, which order-service
     * reports to the buyer
     */
    @ExceptionHandler(ResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public void productUnavailable() {
    }

    /**
     * Populates a cart line item with product name and price from catalog-service
     */
    private CartItemResponse toItemResponse(CartItem item) {
        var product = catalogServiceClient.getProduct(item.getProductId());
        return new CartItemResponse(
                product.id(),
                product.name(),
                item.getQuantity(),
                product.price(),
                product.sellerProfileId(),
                item.getId(),
                item.getRevision());
    }
}
