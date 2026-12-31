package com.jade.marketplace.order;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import com.jade.marketplace.shipping.PlaceOrderRequest;

import jakarta.validation.Valid;

/**
 * GraphQL for mutating order data
 */
@Controller
public class OrderMutation {

    private final OrderService orderService;

    /**
     * Constructor
     */
    public OrderMutation(OrderService orderService) {
        this.orderService = orderService;
    }

    /**
     * Places an order from user's cart with a shipping address
     */
    @MutationMapping
    @PreAuthorize("hasAnyRole('BUYER', 'SELLER')")
    public Order placeOrder(@Argument @Valid PlaceOrderRequest request, @Argument String idempotencyKey) {
        return orderService.placeOrder(request, idempotencyKey);
    }

    /**
     * Cancels an order
     */
    @MutationMapping
    @PreAuthorize("hasAnyRole('BUYER', 'SELLER')")
    public Order cancelOrder(@Argument Long id) {
        return orderService.cancelOrder(id);
    }

    /**
     * Marks an order as shipped for the current seller
     */
    @MutationMapping
    @PreAuthorize("hasRole('SELLER')")
    public SellerFulfillment markOrderShipped(@Argument Long id) {
        return orderService.markOrderShipped(id);
    }

    /**
     * Marks an order as delivered for the current seller
     */
    @MutationMapping
    @PreAuthorize("hasRole('SELLER')")
    public SellerFulfillment markOrderDelivered(@Argument Long id) {
        return orderService.markOrderDelivered(id);
    }
}
