package com.jade.internalauth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class InternalServiceAuthenticationFilterTest {

    final InternalServiceAuthenticationFilter filter = new InternalServiceAuthenticationFilter(
            InternalServiceTokensTest.inventory());

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse run(MockHttpServletRequest request, MockFilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    private MockHttpServletRequest internal(String authorization) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/internal/inventory/validate");
        r.setRequestURI("/internal/inventory/validate");
        if (authorization != null) {
            r.addHeader(InternalServiceAuthenticationFilter.HEADER, authorization);
        }
        return r;
    }

    @Test
    void validTokenAddsOnlyThatCallersAuthority() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        var response = run(internal("Bearer " + InternalServiceTokensTest.order().issue("inventory-service")), chain);
        assertEquals(200, response.getStatus());
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals(List.of("SERVICE_order-service"), auth.getAuthorities().stream().map(Object::toString).toList());
    }

    @Test
    void endUserIdentityIsPreservedAndServiceAuthorityIsAdded() throws Exception {
        Object principal = new Object();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null,
                List.of(new SimpleGrantedAuthority("ROLE_SELLER"))));
        run(internal("Bearer " + InternalServiceTokensTest.order().issue("inventory-service")), new MockFilterChain());
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertEquals(principal, auth.getPrincipal());
        var names = auth.getAuthorities().stream().map(Object::toString).toList();
        assertTrue(names.contains("ROLE_SELLER") && names.contains("SERVICE_order-service"));
    }

    @Test
    void missingHeaderGrantsNoServiceAuthority() throws Exception {
        var response = run(internal(null), new MockFilterChain());
        assertEquals(200, response.getStatus()); // the filter chain's authorization rules then reject the call
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void invalidServiceTokenIsRejectedWith401AndNeverReachesTheEndpoint() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        var response = run(internal("Bearer not-a-valid-token"), chain);
        assertEquals(401, response.getStatus());
        assertNull(chain.getRequest(), "request must not continue down the chain");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void aPlainServiceNameHeaderIsNeverTrusted() throws Exception {
        MockHttpServletRequest r = internal("order-service");
        r.addHeader("X-Service-Name", "order-service");
        var response = run(r, new MockFilterChain());
        assertEquals(401, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void nonInternalPathsAreIgnored() throws Exception {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/graphql");
        r.setRequestURI("/graphql");
        r.addHeader(InternalServiceAuthenticationFilter.HEADER, "Bearer garbage");
        assertEquals(200, run(r, new MockFilterChain()).getStatus());
    }
}
