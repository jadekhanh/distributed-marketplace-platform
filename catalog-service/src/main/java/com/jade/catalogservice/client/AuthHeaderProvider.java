package com.jade.catalogservice.client;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Reads the Authorization header from the current HTTP request for outbound
 * service calls
 */
public final class AuthHeaderProvider {

    private AuthHeaderProvider() {
    }

    /**
     * Returns the Bearer token from the incoming request, or null when not in a web
     * request
     */
    public static String getAuthorizationHeader() {
        // get Spring wrapper around the current servlet request
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        // no active HTTP request (e.g. background thread)
        if (attributes == null) {
            return null;
        }
        // unwrap the HttpServletRequest
        HttpServletRequest request = attributes.getRequest();
        // return Authorization header (e.g. Bearer eyJ...)
        return request.getHeader("Authorization");
    }
}
