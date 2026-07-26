package com.jade.sellerservice.user;

import com.jade.sellerservice.common.constants.RoleConstants;

/**
 * Marketplace roles decoded from the JWT for Spring Security in seller-service
 *
 * BUYER -> Can view seller profiles but cannot manage a storefront
 * SELLER -> Can create and manage their own seller profile and dashboard
 * ADMIN -> Full access to all features and data
 */
public enum Role {
    BUYER(RoleConstants.ROLE_BUYER),
    SELLER(RoleConstants.ROLE_SELLER),
    ADMIN(RoleConstants.ROLE_ADMIN);

    // Spring Security role name (e.g. ROLE_SELLER) used in JWT and @PreAuthorize
    // checks
    private final String authority;

    // Stores the ROLE_* string passed to each enum constant above
    Role(String authority) {
        this.authority = authority;
    }

    /**
     * Returns the Spring Security authority name for this role
     *
     * Example: Role.SELLER -> "ROLE_SELLER"
     */
    public String getAuthority() {
        return authority;
    }
}
