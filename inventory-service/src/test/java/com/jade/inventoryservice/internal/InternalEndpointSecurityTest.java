package com.jade.inventoryservice.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.jade.internalauth.InternalAuthAutoConfiguration;
import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import com.jade.internalauth.InternalServiceTokens;
import com.jade.inventoryservice.security.JwtFilter;
import com.jade.inventoryservice.security.JwtService;
import com.jade.inventoryservice.security.SecurityConfig;
import com.jade.inventoryservice.inventory.InventoryValidationService;
import com.jade.inventoryservice.inventory.InventoryManagementService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Real Spring Security filter chain + method security in front of the real internal controller;
 * only the business collaborators are test doubles. Synthetic identities and keys only.
 *
 * Admitted = the request got past authentication and authorization (any status except 401/403).
 */
@WebMvcTest(controllers = com.jade.inventoryservice.internal.InternalInventoryController.class)
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, InternalAuthAutoConfiguration.class })
@TestPropertySource(properties = {
        "jwt.secret=" + InternalEndpointSecurityTest.USER_JWT_SECRET,
        "jwt.expiration-ms=3600000",
        "internal-auth.callers.order-service=test-only-synthetic-internal-key-order-service-0123456789abcdef",
        "internal-auth.callers.cart-service=test-only-synthetic-internal-key-cart-service-0123456789abcdef",
        "internal-auth.callers.catalog-service=test-only-synthetic-internal-key-catalog-service-0123456789abcdef"
})
class InternalEndpointSecurityTest {

    static final String USER_JWT_SECRET = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final String SELF = "inventory-service";
    static final List<String> CONFIGURED_CALLERS = List.of("order-service", "cart-service", "catalog-service");

    @Autowired MockMvc mvc;
    @MockitoBean InventoryValidationService validationService;
    @MockitoBean InventoryManagementService managementService;

    record Ep(HttpMethod method, String path, String body, Set<String> callers, String user) {
        @Override
        public String toString() {
            return method + " " + path;
        }
    }

    static Stream<Ep> endpoints() {
        return Stream.of(
                new Ep(HttpMethod.POST, "/internal/inventory/validate", "{\"productId\":1,\"quantity\":1}", Set.of("order-service", "cart-service"), null),
                new Ep(HttpMethod.POST, "/internal/inventory", "{\"productId\":1,\"quantity\":5}", Set.of("catalog-service"), null),
                new Ep(HttpMethod.PUT, "/internal/inventory/1", "{\"quantity\":5}", Set.of("catalog-service"), null),
                new Ep(HttpMethod.POST, "/internal/inventory/availability", "{\"productIds\":[1]}", Set.of("catalog-service"), null)
        );
    }

    /** Callers tell "not enough" and "no such product" apart from a failing service by these statuses. */
    @Test
    void stockRefusalsAreNotServerErrors() throws Exception {
        for (var refusal : java.util.Map.of(
                new com.jade.inventoryservice.exception.ProductOutOfStockException("x"), 409,
                new com.jade.inventoryservice.exception.ResourceNotFoundException("x"), 404).entrySet()) {
            org.mockito.Mockito.doThrow(refusal.getKey()).when(validationService).validateAvailableStock(1L, 1);

            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post("/internal/inventory/validate")
                    .header(com.jade.internalauth.InternalServiceAuthenticationFilter.HEADER,
                            "Bearer " + serviceToken("cart-service", SELF, "cart-service"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"productId\":1,\"quantity\":1}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                            .is(refusal.getValue()));
        }
    }

    // ---- helpers ----

    static String key(String service) {
        return "test-only-synthetic-internal-key-" + service + "-0123456789abcdef";
    }

    static String serviceToken(String caller, String audience, String signingKeyOwner) {
        InternalAuthProperties p = new InternalAuthProperties();
        p.setServiceName(caller);
        p.setSigningKey(key(signingKeyOwner));
        return new InternalServiceTokens(p, USER_JWT_SECRET).issue(audience);
    }

    static String userToken(String role) {
        return Jwts.builder().subject(role.toLowerCase() + "@example.test").claim("userId", 7)
                .claim("roles", List.of("ROLE_" + role)).issuedAt(new Date())
                .expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(USER_JWT_SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    MockHttpServletRequestBuilder request(Ep ep, String userRole, String serviceHeader) {
        MockHttpServletRequestBuilder rb = MockMvcRequestBuilders.request(ep.method(), ep.path());
        if (ep.body() != null) {
            rb.contentType(MediaType.APPLICATION_JSON).content(ep.body());
        }
        if (userRole != null) {
            rb.header("Authorization", "Bearer " + userToken(userRole));
        }
        if (serviceHeader != null) {
            rb.header(InternalServiceAuthenticationFilter.HEADER, serviceHeader);
        }
        return rb;
    }

    int status(MockHttpServletRequestBuilder rb) throws Exception {
        try {
            return mvc.perform(rb).andReturn().getResponse().getStatus();
        } catch (jakarta.servlet.ServletException controllerFailure) {
            // the controller ran (and a collaborator double returned nothing): authorization let it in
            return 599;
        }
    }

    void assertDenied(MockHttpServletRequestBuilder rb, int expected, String why) throws Exception {
        var response = mvc.perform(rb).andReturn().getResponse();
        assertEquals(expected, response.getStatus(), why);
        assertEquals("", response.getContentAsString(), "denied responses must not carry data: " + why);
        verifyNoInteractions(validationService, managementService); // nothing behind the controller may run for a denied call
    }

    void assertAdmitted(MockHttpServletRequestBuilder rb, String why) throws Exception {
        int s = status(rb);
        assertTrue(s != 401 && s != 403, why + " was refused with " + s);
    }

    static String requiredUserRole(Ep ep) {
        return "ADMIN".equals(ep.user()) ? "ADMIN" : "BUYER";
    }

    // ---- rules ----

    @ParameterizedTest @MethodSource("endpoints")
    void anonymousCallerIsRejected(Ep ep) throws Exception {
        assertDenied(request(ep, null, null), 401, "anonymous " + ep);
    }

    @ParameterizedTest @MethodSource("endpoints")
    void anEndUserTokenAloneNeverReachesAServiceOnlyOperation(Ep ep) throws Exception {
        for (String role : List.of("BUYER", "SELLER", "ADMIN")) {
            assertDenied(request(ep, role, null), 403, role + " token alone on " + ep);
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void aCallerNameWithoutAProofIsNeverTrusted(Ep ep) throws Exception {
        for (String caller : CONFIGURED_CALLERS) {
            var rb = request(ep, "ADMIN", null).header("X-Service-Name", caller)
                    .header("X-Forwarded-Service", caller).header("X-Caller", caller);
            assertDenied(rb, 403, "plain caller-name headers on " + ep);
            assertDenied(request(ep, "ADMIN", caller), 401, "bare service name as credential on " + ep);
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void entitledCallersAreAdmitted(Ep ep) throws Exception {
        for (String caller : ep.callers()) {
            String userRole = ep.user() == null ? null : requiredUserRole(ep);
            assertAdmitted(request(ep, userRole, "Bearer " + serviceToken(caller, SELF, caller)),
                    caller + " on " + ep);
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void entitledCallersAreAdmittedWithAnAdminUserToo(Ep ep) throws Exception {
        for (String caller : ep.callers()) {
            assertAdmitted(request(ep, "ADMIN", "Bearer " + serviceToken(caller, SELF, caller)),
                    caller + "+ADMIN on " + ep);
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void authenticatedButNotEntitledServicesAreRejected(Ep ep) throws Exception {
        for (String caller : CONFIGURED_CALLERS) {
            if (!ep.callers().contains(caller)) {
                assertDenied(request(ep, "ADMIN", "Bearer " + serviceToken(caller, SELF, caller)), 403,
                        caller + " must not use " + ep);
            }
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void userLevelRequirementsSurviveAValidServiceToken(Ep ep) throws Exception {
        if (ep.user() == null) {
            return;
        }
        for (String caller : ep.callers()) {
            String header = "Bearer " + serviceToken(caller, SELF, caller);
            // no end-user identity at all
            assertDenied(request(ep, null, header), 403, caller + " without a user on " + ep);
            if ("ADMIN".equals(ep.user())) {
                assertDenied(request(ep, "BUYER", header), 403, caller + " with a non-admin user on " + ep);
                assertDenied(request(ep, "SELLER", header), 403, caller + " with a seller user on " + ep);
            }
        }
    }

    @ParameterizedTest @MethodSource("endpoints")
    void invalidServiceCredentialsAreRejected(Ep ep) throws Exception {
        String anyCaller = CONFIGURED_CALLERS.get(0);
        // signed with a key that is not the configured key of that caller
        assertDenied(request(ep, "ADMIN", "Bearer " + serviceToken(anyCaller, SELF, "attacker-" + anyCaller)), 401,
                "wrong key on " + ep);
        // a perfectly valid token, but addressed to a different service
        assertDenied(request(ep, "ADMIN", "Bearer " + serviceToken(anyCaller, "some-other-service", anyCaller)), 401,
                "wrong audience on " + ep);
        // a service that is not configured as a caller at all
        assertDenied(request(ep, "ADMIN", "Bearer " + serviceToken("unknown-service", SELF, "unknown-service")), 401,
                "unknown caller on " + ep);
        // an end-user JWT presented as the service credential
        assertDenied(request(ep, null, "Bearer " + userToken("ADMIN")), 401, "user token as service token on " + ep);
        // malformed
        assertDenied(request(ep, "ADMIN", "Bearer garbage"), 401, "garbage on " + ep);
    }

    @ParameterizedTest @MethodSource("endpoints")
    void invalidEndUserTokensAreTreatedAsAnonymous(Ep ep) throws Exception {
        var rb = request(ep, null, null).header("Authorization", "Bearer not.a.jwt");
        assertDenied(rb, 401, "malformed user token on " + ep);
    }

    @Test
    void unknownInternalPathsAreClosedToEndUsers() throws Exception {
        assertDenied(MockMvcRequestBuilders.get("/internal/does-not-exist")
                .header("Authorization", "Bearer " + userToken("ADMIN")), 403, "unlisted internal path");
    }
}
