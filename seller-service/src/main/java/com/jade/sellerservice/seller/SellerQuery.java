package com.jade.sellerservice.seller;

import java.util.List;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

/**
 * GraphQL queries for reading seller data
 */
@Controller
public class SellerQuery {

    private final SellerService sellerService;
    private final SellerDashboardService sellerDashboardService;

    /**
     * Constructor
     */
    public SellerQuery(SellerService sellerService, SellerDashboardService sellerDashboardService) {
        this.sellerService = sellerService;
        this.sellerDashboardService = sellerDashboardService;
    }

    /**
     * Return all seller profiles
     */
    @QueryMapping
    public List<SellerProfile> sellers() {
        return sellerService.findAllSellers();
    }

    /**
     * Return one seller by their id
     */
    @QueryMapping
    public SellerProfile seller(@Argument Long id) {
        return sellerService.findById(id);
    }

    /**
     * Return the seller profile owned by the current user
     */
    @QueryMapping
    @PreAuthorize("hasRole('SELLER')")
    public SellerProfile mySellerProfile() {
        return sellerService.getSellerProfile();
    }

    /**
     * Return seller dashboard summary for the current seller
     */
    @QueryMapping
    @PreAuthorize("hasRole('SELLER')")
    public SellerDashboard sellerDashboard() {
        return sellerDashboardService.getDashboard();
    }

}
