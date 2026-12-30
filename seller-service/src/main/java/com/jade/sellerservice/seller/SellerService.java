package com.jade.sellerservice.seller;

import java.util.List;

import org.springframework.stereotype.Service;

import com.jade.sellerservice.client.AuthServiceClient;
import com.jade.sellerservice.exception.ResourceNotFoundException;
import com.jade.sellerservice.exception.ValidationException;
import com.jade.sellerservice.security.CurrentUserService;

import jakarta.transaction.Transactional;

@Service
public class SellerService {

    private final SellerRepository sellerRepository;
    private final CurrentUserService currentUserService;
    private final AuthServiceClient authServiceClient;

    public SellerService(SellerRepository sellerRepository, CurrentUserService currentUserService,
            AuthServiceClient authServiceClient) {
        this.sellerRepository = sellerRepository;
        this.currentUserService = currentUserService;
        this.authServiceClient = authServiceClient;
    }

    /**
     * Creates a seller profile for the logged-in user and grants the SELLER role in
     * auth-service
     */
    @Transactional
    public SellerProfile createSellerProfile(CreateSellerProfileRequest request) {
        Long userId = currentUserService.getCurrentUserId();

        if (sellerRepository.existsByUserId(userId)) {
            throw new ValidationException("This user already has a seller profile");
        }

        if (sellerRepository.existsByStoreName(request.storeName())) {
            throw new ValidationException("Store name is already taken");
        }

        SellerProfile sellerProfile = new SellerProfile(userId, request.storeName(), request.description());
        SellerProfile savedProfile = sellerRepository.save(sellerProfile);
        authServiceClient.addSellerRole();
        return savedProfile;
    }

    /**
     * Returns the seller profile owned by the currently logged-in user
     */
    public SellerProfile getSellerProfile() {
        Long userId = currentUserService.getCurrentUserId();
        return sellerRepository.findByUserId(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Seller profile cannot be found for current user"));
    }

    /**
     * Returns a seller profile by id or throws if it does not exist
     */
    public SellerProfile findById(Long id) {
        return sellerRepository.findById(id).orElseThrow(
                () -> new ResourceNotFoundException("Seller profile cannot be found with id: " + id));
    }

    /**
     * Returns every seller profile in the database
     */
    public List<SellerProfile> findAllSellers() {
        return sellerRepository.findAll();
    }

    /**
     * Updates the current user's store name and/or description
     */
    @Transactional
    public SellerProfile updateSellerProfile(UpdateSellerProfileRequest request) {
        SellerProfile sellerProfile = getSellerProfile();
        ensureSellerIsActive(sellerProfile);

        if (request.storeName() != null && !request.storeName().isBlank()) {
            boolean storeNameChanged = !request.storeName().equals(sellerProfile.getStoreName());
            if (storeNameChanged && sellerRepository.existsByStoreName(request.storeName())) {
                throw new ValidationException("Store name is already taken");
            }
            sellerProfile.setStoreName(request.storeName());
        }

        if (request.description() != null && !request.description().isBlank()) {
            sellerProfile.setDescription(request.description());
        }

        return sellerRepository.save(sellerProfile);
    }

    /**
     * Blocks seller mutations when the seller profile is deactivated
     */
    private void ensureSellerIsActive(SellerProfile sellerProfile) {
        if (!sellerProfile.isActive()) {
            throw new ValidationException("Seller profile is deactivated");
        }
    }

    /**
     * Suspends new selling for a storefront (admin). The profile and the SELLER role stay, so that the owner can
     * still ship and deliver existing orders: this is not a fraud suspension or an account ban.
     */
    @Transactional
    public SellerProfile deactivateSellerProfile(Long id) {
        SellerProfile sellerProfile = findById(id);
        if (!sellerProfile.isActive()) {
            throw new ValidationException("Seller profile is already inactive");
        }
        sellerProfile.deactivate();
        return sellerRepository.save(sellerProfile);
    }

    /**
     * Closes the current user's storefront. Nothing is deleted: existing orders name this profile, and only its
     * owner can fulfil them. A closed store cannot be reopened or replaced by a new one.
     */
    @Transactional
    public boolean closeSellerProfile() {
        SellerProfile sellerProfile = getSellerProfile();
        ensureSellerIsActive(sellerProfile);
        sellerProfile.deactivate();
        sellerRepository.save(sellerProfile);
        return true;
    }
}
