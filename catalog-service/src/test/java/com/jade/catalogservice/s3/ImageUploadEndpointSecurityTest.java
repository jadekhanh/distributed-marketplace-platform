package com.jade.catalogservice.s3;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.jade.catalogservice.security.JwtFilter;
import com.jade.catalogservice.security.JwtService;
import com.jade.catalogservice.security.SecurityConfig;
import com.jade.internalauth.InternalAuthAutoConfiguration;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** Real filter chain + method security in front of the real upload controller. */
@WebMvcTest(controllers = ImageUploadController.class)
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, InternalAuthAutoConfiguration.class })
@TestPropertySource(properties = {
        "jwt.secret=" + ImageUploadEndpointSecurityTest.JWT,
        "jwt.expiration-ms=3600000",
        "internal-auth.signing-key=test-only-synthetic-internal-key-catalog-service-0123456789abcdef",
        "internal-auth.callers.cart-service=test-only-synthetic-internal-key-cart-service-0123456789abcdef",
        "internal-auth.callers.review-service=test-only-synthetic-internal-key-review-service-0123456789abcdef",
        "internal-auth.callers.seller-service=test-only-synthetic-internal-key-seller-service-0123456789abcdef"
})
class ImageUploadEndpointSecurityTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";

    @Autowired MockMvc mvc;
    @MockitoBean ImageUploadService imageUploadService;

    static String token(String role) {
        return "Bearer " + Jwts.builder().subject(role.toLowerCase() + "@example.test").claim("userId", 7)
                .claim("roles", List.of("ROLE_" + role)).expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder upload() {
        return MockMvcRequestBuilders.multipart("/products/10/images")
                .file(new MockMultipartFile("file", "a.png", "image/png", new byte[] { 1 }));
    }

    @Test
    void anonymousIsRejected() throws Exception {
        mvc.perform(upload()).andExpect(status().isUnauthorized());
        verifyNoInteractions(imageUploadService);
    }

    @Test
    void buyerAndAdminAreRejected() throws Exception {
        mvc.perform(upload().header("Authorization", token("BUYER"))).andExpect(status().isForbidden());
        mvc.perform(upload().header("Authorization", token("ADMIN"))).andExpect(status().isForbidden());
        verifyNoInteractions(imageUploadService);
    }

    @Test
    void invalidTokenIsRejectedAsAnonymous() throws Exception {
        mvc.perform(upload().header("Authorization", "Bearer not.a.jwt")).andExpect(status().isUnauthorized());
        verifyNoInteractions(imageUploadService);
    }

    @Test
    void sellerReachesTheServiceWhichThenChecksOwnership() throws Exception {
        mvc.perform(upload().header("Authorization", token("SELLER"))).andExpect(status().isOk());
        verify(imageUploadService).uploadProductImage(eq(10L), any());
    }
}
