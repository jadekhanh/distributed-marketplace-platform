package com.jade.marketplace.shipping;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.lang.NonNull;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import jakarta.validation.Valid;

/**
 * GraphQL mutations for saved shipping addresses
 */
@Controller
public class ShippingAddressMutation {

    private final ShippingAddressService shippingAddressService;

    /**
     * Constructor
     */
    public ShippingAddressMutation(ShippingAddressService shippingAddressService) {
        this.shippingAddressService = shippingAddressService;
    }

    /**
     * Updates a saved shipping address for the current buyer
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public ShippingAddress updateShippingAddress(
            @Argument @NonNull Long id,
            @Argument @Valid UpdateShippingAddressRequest request) {
        return shippingAddressService.updateShippingAddress(id, request);
    }

    /**
     * Deletes a saved shipping address for the current buyer
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public boolean deleteShippingAddress(@Argument @NonNull Long id) {
        return shippingAddressService.deleteShippingAddress(id);
    }

    /**
     * Sets the default saved shipping address for the current buyer
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public ShippingAddress setDefaultShippingAddress(@Argument @NonNull Long id) {
        return shippingAddressService.setDefaultShippingAddress(id);
    }
}
