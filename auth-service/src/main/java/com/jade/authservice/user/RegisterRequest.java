package com.jade.authservice.user;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Data required inside request to register a new user
 *
 * This is a record type instead of class because it only carries request data
 * Getter functions such as constructor, getEmail(), getPassword(), getfirstName(), getlastName() are automatically generates
 * Do not have setter functions
 */
public record RegisterRequest(

        // String email must be @NotBlank and @Email type
        @NotBlank(message = "Email is required")
        @Email(message = "Email must be valid")
        @Size(max = 255, message = "Email can only have at most 255 characters")
        String email,

        // String password must be @NotBlank and have a min @Size of 8
        @NotBlank(message = "Password is required")
        @Size(min = 8, message = "Password must be at least 8 characters")
        @Size(max = 72, message = "Password can only have at most 72 characters")
        String password,

        // String firstName must be @NotBlank
        @NotBlank(message = "First name is required")
        @Size(max = 255, message = "First name can only have at most 255 characters")
        String firstName,

        // String lastName must be @NotBlank
        @NotBlank(message = "Last name is required")
        @Size(max = 255, message = "Last name can only have at most 255 characters")
        String lastName,

        // Role is optional: omitted or explicit null defaults to BUYER in UserService.register.
        // ADMIN is rejected there, and an unknown role value is rejected by the GraphQL enum.
        Role role

) {
}