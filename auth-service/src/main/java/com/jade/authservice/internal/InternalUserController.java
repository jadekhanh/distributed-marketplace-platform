package com.jade.authservice.internal;

import com.jade.internalauth.InternalAuthorization;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.jade.authservice.user.Role;
import com.jade.authservice.user.User;
import com.jade.authservice.user.UserService;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller lets seller-service add or remove the SELLER role on
 * the
 * currently logged-in user without exposing those operations on the public auth
 * API
 */
@RestController
@RequestMapping("/internal/users")
public class InternalUserController {

    private final UserService userService;

    public InternalUserController(UserService userService) {
        this.userService = userService;
    }

    /**
     * Returns a user by id for cross-service GraphQL resolution
     */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('SERVICE_order-service')")
    public UserResponse getUserById(@PathVariable Long id) {
        return toResponse(userService.findById(id));
    }

    /**
     * Grants the SELLER role to the user identified by the forwarded JWT
     */
    @PostMapping("/me/roles/seller")
    @PreAuthorize("hasAuthority('SERVICE_seller-service')" + " and " + InternalAuthorization.END_USER)
    public ResponseEntity<Void> addSellerRole() {
        // Update the user's roles to include the SELLER role
        userService.addSellerRoleToCurrentUser();

        // Returns a 204 No Content (success, nothing to return) response with an empty
        // body
        return ResponseEntity.noContent().build();
    }

    /**
     * Removes the SELLER role from the user identified by the forwarded JWT
     */
    @DeleteMapping("/me/roles/seller")
    @PreAuthorize("hasAuthority('SERVICE_seller-service')" + " and " + InternalAuthorization.END_USER)
    public ResponseEntity<Void> removeSellerRole() {
        // Remove the SELLER role from the user's roles
        userService.removeSellerRoleFromCurrentUser();

        // Returns a 204 No Content (success, nothing to return) response with an empty
        // body
        return ResponseEntity.noContent().build();
    }

    /**
     * Removes the SELLER role from the user identified by the user id
     */
    @DeleteMapping("/{userId}/roles/seller")
    @PreAuthorize("hasAuthority('SERVICE_seller-service') and hasRole('ADMIN')")
    public ResponseEntity<Void> removeSellerRoleForUser(@PathVariable Long userId) {
        userService.removeSellerRoleFromUser(userId);
        return ResponseEntity.noContent().build();
    }

    private UserResponse toResponse(User user) {
        return new UserResponse(
                user.getId(),
                user.getEmail(),
                user.getFirstName(),
                user.getLastName(),
                user.getRoles().stream().map(Role::name).toList(),
                user.getCreatedAt().toString());
    }
}
