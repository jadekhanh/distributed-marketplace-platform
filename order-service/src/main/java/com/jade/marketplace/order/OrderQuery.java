package com.jade.marketplace.order;

import java.util.List;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

/**
 * GraphQL query for order data
 */
@Controller
public class OrderQuery {

    private final OrderService orderService;

    /**
     * Constructor
     */
    public OrderQuery(OrderService orderService) {
        this.orderService = orderService;
    }

    /**
     * Returns an order by its ID for the current user
     */
    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public Order findById(@Argument Long id) {
        return orderService.findByIdForCurrentUser(id);
    }

    /**
     * The current seller's own part of an order, readable before shipping it
     */
    @QueryMapping
    @PreAuthorize("hasRole('SELLER')")
    public SellerFulfillment sellerFulfillment(@Argument Long id) {
        return orderService.sellerFulfillment(id);
    }

    /**
     * Returns current user's order history
     */
    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public List<Order> findAllOrders() {
        return orderService.findAllOrders();
    }

}
