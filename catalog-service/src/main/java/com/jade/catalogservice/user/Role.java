package com.jade.catalogservice.user;

import com.jade.catalogservice.common.constants.RoleConstants;

/**
 * Marketplace roles decoded from the JWT for Spring Security in catalog-service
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
