package com.jade.sellerservice.internal;

import com.jade.internalauth.InternalAuthorization;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.jade.sellerservice.exception.ResourceNotFoundException;
import com.jade.sellerservice.seller.SellerProfile;
import com.jade.sellerservice.seller.SellerService;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller exposes seller profile data for other microservices
 * (catalog-service, order-service, review-service) via their *ServiceClient
 * classes
 */
@RestController
@RequestMapping("/internal/sellers")
public class InternalSellerController {

    private final SellerService sellerService;

    public InternalSellerController(SellerService sellerService) {
        this.sellerService = sellerService;
    }

    /**
     * Returns the seller profile for the user identified by the forwarded JWT
     */
    @GetMapping("/me")
    @PreAuthorize("hasAnyAuthority('SERVICE_order-service','SERVICE_catalog-service')" + " and " + InternalAuthorization.END_USER)
    public SellerProfileResponse getMySellerProfile() {
        // toReponse() = helper method that converts a SellerProfile entity to JSON
        return toResponse(sellerService.getSellerProfile());
    }

    /**
     * Returns a seller profile by profile id for cross-service lookups
     */
    @GetMapping("/{id}")
    @PreAuthorize("hasAnyAuthority('SERVICE_catalog-service','SERVICE_review-service')")
    public SellerProfileResponse getSellerProfile(@PathVariable Long id) {
        // toReponse() = helper method that converts a SellerProfile entity to JSON
        return toResponse(sellerService.findById(id));
    }

    /**
     * A seller that does not exist is a 404, so that callers can tell it apart from this service failing
     */
    @ExceptionHandler(ResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public void sellerNotFound() {
    }

    /**
     * Maps a SellerProfile entity to the JSON response shape expected by clients
     */
    private SellerProfileResponse toResponse(SellerProfile profile) {
        return new SellerProfileResponse(profile.getId(), profile.getUserId(), profile.getStoreName(),
                profile.isActive());
    }
}
