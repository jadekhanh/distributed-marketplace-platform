package com.jade.internalauth;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

/**
 * Authorization rules for /internal/** requests.
 */
public final class InternalAuthorization {

    /** Role check that is only satisfied when an end-user JWT accompanied the call. */
    public static final String END_USER = "hasAnyRole('BUYER','SELLER','ADMIN')";

    private InternalAuthorization() {
    }

    /**
     * URL-level default for /internal/**: the request must carry a verified service
     * identity. Individual endpoints then narrow this to specific callers with
     * @PreAuthorize, so a new internal endpoint without an annotation is still
     * closed to ordinary user tokens.
     */
    public static AuthorizationManager<RequestAuthorizationContext> requireVerifiedService() {
        return (authentication, context) -> {
            var auth = authentication.get();
            boolean service = auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                    .anyMatch(a -> a.getAuthority().startsWith(InternalCallers.AUTHORITY_PREFIX));
            return new AuthorizationDecision(service);
        };
    }
}
