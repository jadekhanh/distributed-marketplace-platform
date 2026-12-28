package com.jade.sellerservice.seller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.graphql.GraphQlAutoConfiguration;
import org.springframework.boot.autoconfigure.graphql.servlet.GraphQlWebMvcAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.internalauth.InternalAuthAutoConfiguration;
import com.jade.sellerservice.exception.GlobalExceptionHandler;
import com.jade.sellerservice.security.JwtFilter;
import com.jade.sellerservice.security.JwtService;
import com.jade.sellerservice.security.SecurityConfig;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** GraphQL over HTTP through the real filter chain: storefront management and admin deactivation. */
@WebMvcTest(controllers = { SellerMutation.class, SellerQuery.class })
@ImportAutoConfiguration({ GraphQlAutoConfiguration.class, GraphQlWebMvcAutoConfiguration.class })
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, InternalAuthAutoConfiguration.class,
        GlobalExceptionHandler.class })
@TestPropertySource(properties = {
        "jwt.secret=" + SellerGraphQlHttpSecurityTest.JWT,
        "jwt.expiration-ms=3600000",
        "internal-auth.signing-key=test-only-synthetic-internal-key-seller-service-0123456789abcdef",
        "internal-auth.callers.order-service=test-only-synthetic-internal-key-order-service-0123456789abcdef",
        "internal-auth.callers.catalog-service=test-only-synthetic-internal-key-catalog-service-0123456789abcdef",
        "internal-auth.callers.review-service=test-only-synthetic-internal-key-review-service-0123456789abcdef"
})
class SellerGraphQlHttpSecurityTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired MockMvc mvc;
    @MockitoBean SellerService sellerService;
    @MockitoBean SellerDashboardService dashboardService;

    static String token(String role) {
        return "Bearer " + Jwts.builder().subject(role.toLowerCase() + "@example.test").claim("userId", 7)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }

    JsonNode post(String query, String authorization) throws Exception {
        var rb = MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("query", query)));
        if (authorization != null) {
            rb.header("Authorization", authorization);
        }
        var r = mvc.perform(rb).andReturn().getResponse();
        assertEquals(200, r.getStatus());
        return JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8));
    }

    static boolean denied(JsonNode body) {
        return body.hasNonNull("errors") && "Access Denied".equals(body.get("errors").get(0).get("message").asText());
    }

    @Test
    void onlyAdminsCanDeactivateAStorefront() throws Exception {
        String q = "mutation { deactivateSeller(id: 5) { id } }";
        for (String role : List.of("BUYER", "SELLER")) {
            assertTrue(denied(post(q, token(role))), role);
        }
        assertTrue(denied(post(q, null)));
        verifyNoInteractions(sellerService);
    }

    @Test
    void storefrontEditingIsSellerOnlyAndAlwaysActsOnTheCallersOwnProfile() throws Exception {
        for (String q : List.of("mutation { updateMySellerProfile(request: {storeName: \"x\"}) { id } }",
                "mutation { deleteMySellerProfile }", "{ mySellerProfile { id } }", "{ sellerDashboard { totalOrders } }")) {
            assertTrue(denied(post(q, null)), q);
            assertTrue(denied(post(q, token("BUYER"))), q);
            assertTrue(denied(post(q, token("ADMIN"))), q);
        }
        verifyNoInteractions(sellerService, dashboardService);
    }

    @Test
    void creatingAStorefrontNeedsAnyAuthenticatedUserButNotAnonymous() throws Exception {
        String q = "mutation { createSellerProfile(request: {storeName: \"Synthetic Store\", description: \"d\"}) { id } }";
        assertTrue(denied(post(q, null)));
        verifyNoInteractions(sellerService);
        JsonNode buyer = post(q, token("BUYER"));
        assertFalse(denied(buyer), buyer.toString());
        verify(sellerService).createSellerProfile(org.mockito.ArgumentMatchers.any());
    }
}
