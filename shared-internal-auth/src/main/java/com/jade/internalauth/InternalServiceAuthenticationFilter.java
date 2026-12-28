package com.jade.internalauth;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Verifies the {@value #HEADER} header on /internal/** requests and, when it is
 * valid, adds the caller's SERVICE_&lt;name&gt; authority to the request's
 * authentication. The end-user identity (Authorization header, handled by the
 * service's own JwtFilter) is kept untouched, so user-level checks still work.
 *
 * Only a signature-verified token produces an authority; no header, and no
 * caller-supplied name, is trusted on its own. A present-but-invalid service
 * token is rejected with 401.
 */
public class InternalServiceAuthenticationFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Service-Authorization";
    private static final String PREFIX = "Bearer ";

    private final InternalServiceTokens tokens;

    public InternalServiceAuthenticationFilter(InternalServiceTokens tokens) {
        this.tokens = tokens;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HEADER);
        if (header == null) {
            chain.doFilter(request, response);
            return;
        }
        Optional<String> caller = header.startsWith(PREFIX) ? tokens.verify(header.substring(PREFIX.length()))
                : Optional.empty();
        if (caller.isEmpty()) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        Authentication current = SecurityContextHolder.getContext().getAuthentication();
        List<GrantedAuthority> authorities = new ArrayList<>();
        Object principal;
        Object credentials = null;
        if (current != null && current.isAuthenticated()) {
            authorities.addAll(current.getAuthorities());
            principal = current.getPrincipal();
            credentials = current.getCredentials();
        } else {
            principal = "service:" + caller.get();
        }
        authorities.add(new SimpleGrantedAuthority(InternalCallers.authorityOf(caller.get())));
        UsernamePasswordAuthenticationToken augmented = new UsernamePasswordAuthenticationToken(principal,
                credentials, authorities);
        if (current != null) {
            augmented.setDetails(current.getDetails());
        }
        SecurityContextHolder.getContext().setAuthentication(augmented);
        chain.doFilter(request, response);
    }
}
