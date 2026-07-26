package com.jade.marketplace.shipping;

import java.util.List;

import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

/**
 * GraphQL queries for saved shipping addresses
 */
@Controller
public class ShippingAddressQuery {

    private final ShippingAddressService shippingAddressService;

    /**
     * Constructor
     */
    public ShippingAddressQuery(ShippingAddressService shippingAddressService) {
        this.shippingAddressService = shippingAddressService;
    }

    /**
     * Returns saved shipping addresses for the current buyer
     */
    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public List<ShippingAddress> savedShippingAddresses() {
        return shippingAddressService.findSavedAddresses();
    }
}
