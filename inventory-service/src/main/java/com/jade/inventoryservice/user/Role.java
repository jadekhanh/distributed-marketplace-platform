package com.jade.inventoryservice.user;

import com.jade.inventoryservice.common.constants.RoleConstants;

/**
 * Marketplace roles decoded from the JWT for Spring Security in cart-service
 *
 * Cart queries and mutations require a logged-in user; the role is read from the token
 */
public enum Role {

    BUYER(RoleConstants.ROLE_BUYER),
    SELLER(RoleConstants.ROLE_SELLER),
    ADMIN(RoleConstants.ROLE_ADMIN);

    // Spring Security role name (e.g. ROLE_BUYER) used in JWT and @PreAuthorize checks
    private final String authority;

    // Stores the ROLE_* string passed to each enum constant above
    Role(String authority) {
        this.authority = authority;
    }

    /**
     * Returns the Spring Security authority name for this role
     *
     * Example: Role.BUYER -> "ROLE_BUYER"
     */
    public String getAuthority() {
        return authority;
    }
}
