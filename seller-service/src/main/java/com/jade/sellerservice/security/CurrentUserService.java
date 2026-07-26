package com.jade.sellerservice.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class CurrentUserService {

    /**
     * Returns the user id stored in Spring Security after JWT authentication
     */
    public Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return ((AuthenticatedUser) authentication.getPrincipal()).getId();
    }
}
