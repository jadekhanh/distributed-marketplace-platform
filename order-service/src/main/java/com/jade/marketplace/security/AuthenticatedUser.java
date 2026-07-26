package com.jade.marketplace.security;

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import com.jade.marketplace.user.Role;

/**
 * Represents the logged-in user stored in Spring Security after JWT validation
 */
public class AuthenticatedUser implements UserDetails {

    private final Long id;
    private final String email;
    private final List<Role> roles;

    /**
     * Creates an authenticated user from JWT claims
     */
    public AuthenticatedUser(Long id, String email, List<Role> roles) {
        this.id = id;
        this.email = email;
        this.roles = roles;
    }

    /**
     * Returns the user id from the JWT
     */
    public Long getId() {
        return id;
    }

    /**
     * Returns the user's email from the JWT
     */
    public String getEmail() {
        return email;
    }

    /**
     * Returns the user's marketplace roles from the JWT
     */
    public List<Role> getRoles() {
        return roles;
    }

    /**
     * Converts marketplace roles into Spring Security authorities for @PreAuthorize
     */
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return roles.stream()
                .map(role -> new SimpleGrantedAuthority("ROLE_" + role.name())) // e.g. BUYER -> ROLE_BUYER
                .collect(Collectors.toList()); // build authority list for Spring Security
    }

    /**
     * Not used because order-service validates JWTs instead of passwords
     */
    @Override
    public String getPassword() {
        return "";
    }

    /**
     * Returns the user's email as the Spring Security username
     */
    @Override
    public String getUsername() {
        return email;
    }

    /**
     * JWT auth does not track account expiration here
     */
    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    /**
     * JWT auth does not track account lock status here
     */
    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    /**
     * JWT auth does not track credential expiration here
     */
    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    /**
     * User is enabled when a valid JWT is present
     */
    @Override
    public boolean isEnabled() {
        return true;
    }
}
