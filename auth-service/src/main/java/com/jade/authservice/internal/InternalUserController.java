package com.jade.authservice.internal;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
     * Grants the SELLER role to the user identified by the forwarded JWT
     */
    @PostMapping("/me/roles/seller")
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
    public ResponseEntity<Void> removeSellerRole() {
        // Remove the SELLER role from the user's roles
        userService.removeSellerRoleFromCurrentUser();

        // Returns a 204 No Content (success, nothing to return) response with an empty
        // body
        return ResponseEntity.noContent().build();
    }
}
