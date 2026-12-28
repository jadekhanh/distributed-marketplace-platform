package com.jade.internalauth;

/**
 * Names of the services and the authority each one receives after its service
 * token has been verified. Use these in @PreAuthorize expressions.
 */
public final class InternalCallers {

    public static final String AUTHORITY_PREFIX = "SERVICE_";

    public static final String ORDER = "order-service";
    public static final String CART = "cart-service";
    public static final String CATALOG = "catalog-service";
    public static final String SELLER = "seller-service";
    public static final String REVIEW = "review-service";

    private InternalCallers() {
    }

    /** Authority granted to a verified caller, e.g. SERVICE_order-service. */
    public static String authorityOf(String serviceName) {
        return AUTHORITY_PREFIX + serviceName;
    }
}
