package com.jade.authservice.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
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
import com.jade.authservice.exception.GlobalExceptionHandler;
import com.jade.authservice.security.JwtFilter;
import com.jade.authservice.security.JwtService;
import com.jade.authservice.security.SecurityConfig;
import com.jade.internalauth.InternalAuthAutoConfiguration;

/**
 * Registration and privileged-role assignment over GraphQL/HTTP through the real filter chain and the
 * real UserService; only persistence is a test double. Synthetic data only.
 */
@WebMvcTest(controllers = { UserMutation.class, UserQuery.class })
@ImportAutoConfiguration({ GraphQlAutoConfiguration.class, GraphQlWebMvcAutoConfiguration.class })
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, UserService.class,
        InternalAuthAutoConfiguration.class, GlobalExceptionHandler.class,
        com.jade.authservice.config.OperationLimitConfig.class })
@TestPropertySource(properties = {
        "jwt.secret=test-only-synthetic-jwt-signing-key-not-for-deployment",
        "jwt.expiration-ms=3600000",
        "internal-auth.callers.order-service=test-only-synthetic-internal-key-order-service-0123456789abcdef",
        "internal-auth.callers.seller-service=test-only-synthetic-internal-key-seller-service-0123456789abcdef"
})
class RegistrationGraphQlHttpSecurityTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired MockMvc mvc;
    @MockitoBean UserRepository userRepository;
    @MockitoBean org.springframework.security.core.userdetails.UserDetailsService userDetailsService;

    JsonNode post(String query) throws Exception {
        var r = mvc.perform(MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("query", query)))).andReturn().getResponse();
        assertEquals(200, r.getStatus());
        return JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8));
    }

    private static String register(String role) {
        return "mutation { register(request: {email: \"synthetic@example.test\", password: \"Syn-pass-12345\", "
                + "firstName: \"Syn\", lastName: \"Thetic\", role: " + role + "}) { token roles } }";
    }

    @Test
    void anonymousSelfRegistrationAsAdminIsRejectedAndNothingIsStored() throws Exception {
        when(userRepository.existsByEmail(anyString())).thenReturn(false);
        JsonNode body = post(register("ADMIN"));
        assertEquals("Cannot self-register as ADMIN", body.get("errors").get(0).get("message").asText());
        assertTrue(!body.hasNonNull("data") || body.get("data").get("register").isNull());
        verify(userRepository, never()).save(any());
    }

    /** The one-root-field limit answers with this and executes nothing. */
    private void assertRefused(String query) throws Exception {
        JsonNode body = post(query);
        assertTrue(body.get("errors").get(0).get("message").asText().contains("maximum query complexity exceeded"), query);
        assertTrue(!body.hasNonNull("data"), query);
        org.mockito.Mockito.verifyNoInteractions(userRepository);
    }

    private static String aliased(String alias) {
        return alias + ": register(request: {email: \"synthetic@example.test\", password: \"Syn-pass-12345\", "
                + "firstName: \"Syn\", lastName: \"Thetic\"}) { userId }";
    }

    @Test
    void severalAccountOperationsInOneRequestAreRefusedBeforeAnyRuns() throws Exception {
        assertRefused("mutation { " + aliased("a") + " " + aliased("b") + " }");
        assertRefused("mutation { " + aliased("a") + " b: login(request: {email: \"x@example.test\", password: \"y\"}) { userId } }");
        assertRefused("mutation { ...Two } fragment Two on Mutation { " + aliased("a") + " " + aliased("b") + " }");
        assertRefused("mutation { ... on Mutation { " + aliased("a") + " " + aliased("b") + " } }");
        assertRefused("{ a: me { id } b: me { id } }");
    }

    @Test
    void oneOperationWithItsWholeSelectionIsAccepted() throws Exception {
        when(userRepository.existsByEmail(anyString())).thenReturn(true);
        JsonNode body = post("mutation { register(request: {email: \"synthetic@example.test\", password: \"Syn-pass-12345\", "
                + "firstName: \"Syn\", lastName: \"Thetic\"}) { token userId email firstName lastName roles __typename } }");
        assertTrue(!body.get("errors").get(0).get("message").asText().contains("complexity"));
        verify(userRepository).existsByEmail("synthetic@example.test");  // it reached the service
        assertEquals("Query", post("{ __typename }").get("data").get("__typename").asText());
        assertTrue(!post("{ __schema { types { name fields { name args { name } type { name kind ofType { name } } } } } }")
                .has("errors"));
    }

    @Test
    void onlyTheNamedOperationOfADocumentIsCounted() throws Exception {
        var r = mvc.perform(MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("operationName", "One",
                        "query", "query One { __typename } query Two { a: me { id } b: me { id } }")))).andReturn().getResponse();
        JsonNode body = JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8));
        assertEquals("Query", body.get("data").get("__typename").asText());
    }

    @Test
    void meRequiresAuthentication() throws Exception {
        JsonNode body = post("{ me { id email } }");
        assertEquals("Access Denied", body.get("errors").get(0).get("message").asText());
    }
}
