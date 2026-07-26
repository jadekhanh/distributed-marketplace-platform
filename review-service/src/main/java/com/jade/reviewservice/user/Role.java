package com.jade.reviewservice.user;

import com.jade.reviewservice.common.constants.RoleConstants;

/**
 * Marketplace roles decoded from the JWT for Spring Security in review-service
 *
 * BUYER, SELLER, and ADMIN map to ROLE_* strings used when checking who is
 * logged in
 * Review create/update/delete is allowed for any authenticated user who owns
 * the review
 */
public enum Role {

    BUYER(RoleConstants.ROLE_BUYER),
    SELLER(RoleConstants.ROLE_SELLER),
    ADMIN(RoleConstants.ROLE_ADMIN);

    // Spring Security role name (e.g. ROLE_BUYER) used in JWT and @PreAuthorize
    // checks
    private final String authority;

    Role(String authority) {
        this.authority = authority;
    }

    public String getAuthority() {
        return authority;
    }
}
