package com.jade.marketplace.user;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.jade.marketplace.security.AuthenticatedUser;

@Service
public class UserService {

    /**
     * Returns the logged-in user decoded from the JWT on this request
     */
    public AuthenticatedUser getCurrentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return (AuthenticatedUser) authentication.getPrincipal();
    }
}
