package com.jade.inventoryservice.security;

import java.io.IOException;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Reads the JWT from the Authorization header and sets the logged-in user on
 * each request
 */
@Component
public class JwtFilter extends OncePerRequestFilter {

    private final JwtService jwtService;

    public JwtFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    /**
     * Validates the Bearer token and stores the user in Spring Security for this
     * request
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        // read Authorization header from the incoming request
        String authHeader = request.getHeader("Authorization");

        // skip JWT handling if header is missing or not a Bearer token
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            // continue the filter chain without setting a user
            filterChain.doFilter(request, response);
            return;
        }

        // remove "Bearer " prefix to get the raw JWT string
        String token = authHeader.substring(7);

        try {
            // only authenticate if no user is set yet and the token is valid
            if (SecurityContextHolder.getContext().getAuthentication() == null && jwtService.isTokenValid(token)) {
                // build the logged-in user from JWT claims
                AuthenticatedUser user = jwtService.toAuthenticatedUser(token);
                // create Spring Security authentication with user and roles
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(user, null,
                        user.getAuthorities());
                // attach request details like IP address to the authentication
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                // store the user on this request so @PreAuthorize can use it
                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
        } catch (RuntimeException ex) {
            // malformed, expired, wrongly signed or unparsable token (or unknown user): treat as
            // unauthenticated, never log the token; protected endpoints then answer 401
            SecurityContextHolder.clearContext();
        }

        // pass the request to the next filter or controller
        filterChain.doFilter(request, response);
    }
}
