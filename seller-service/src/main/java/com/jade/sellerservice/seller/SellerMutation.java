package com.jade.sellerservice.seller;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import jakarta.validation.Valid;

/**
 * GraphQL mutations for changing seller profile data
 */
@Controller
public class SellerMutation {

    private final SellerService sellerService;

    /**
     * Construction
     */
    public SellerMutation(SellerService sellerService) {
        this.sellerService = sellerService;
    }

    /**
     * Creates a seller profile for the current user
     */
    @MutationMapping
    @PreAuthorize("isAuthenticated()")
    public SellerProfile createSellerProfile(@Argument @Valid CreateSellerProfileRequest request) {
        return sellerService.createSellerProfile(request);
    }

    /**
     * Updates a seller profile for the current user
     */
    @MutationMapping
    @PreAuthorize("hasRole('SELLER')")
    public SellerProfile updateMySellerProfile(@Argument @Valid UpdateSellerProfileRequest request) {
        return sellerService.updateSellerProfile(request);
    }

    /**
     * Deletes a seller profile for the current user
     */
    @MutationMapping
    @PreAuthorize("hasRole('SELLER')")
    public boolean deleteMySellerProfile() {
        return sellerService.deleteSellerProfile();
    }

    /**
     * Deactivates a seller profile by an admin
     */
    @MutationMapping
    @PreAuthorize("hasRole('ADMIN')")
    public SellerProfile deactivateSeller(@Argument Long id) {
        return sellerService.deactivateSellerProfile(id);
    }

}
