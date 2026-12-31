package com.jade.reviewservice.review;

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
import com.jade.reviewservice.exception.GlobalExceptionHandler;
import com.jade.reviewservice.security.JwtFilter;
import com.jade.reviewservice.security.JwtService;
import com.jade.reviewservice.security.SecurityConfig;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** GraphQL over HTTP through the real filter chain: review mutations and the admin-only moderation. */
@WebMvcTest(controllers = { ReviewMutation.class, ReviewQuery.class })
@ImportAutoConfiguration({ GraphQlAutoConfiguration.class, GraphQlWebMvcAutoConfiguration.class })
@Import({ SecurityConfig.class, JwtFilter.class, JwtService.class, InternalAuthAutoConfiguration.class,
        GlobalExceptionHandler.class })
@TestPropertySource(properties = {
        "jwt.secret=" + ReviewGraphQlHttpSecurityTest.JWT,
        "jwt.expiration-ms=3600000",
        "internal-auth.signing-key=test-only-synthetic-internal-key-review-service-0123456789abcdef"
})
class ReviewGraphQlHttpSecurityTest {

    static final String JWT = "test-only-synthetic-jwt-signing-key-not-for-deployment";
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired MockMvc mvc;
    @MockitoBean ReviewService reviewService;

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

    /** The limits are enforced at the mutation, not only declared on the request. */
    @Test
    void anOutOfRangeRatingNeverReachesTheService() throws Exception {
        for (int rating : new int[] { 0, 6 }) {
            JsonNode body = post("mutation { createReview(request: {productId: 1, rating: " + rating + "}) { id } }",
                    token("BUYER"));
            assertTrue(body.hasNonNull("errors"), body.toString());
        }
        org.mockito.Mockito.verifyNoInteractions(reviewService);
    }

    @Test
    void anonymousCannotWriteReviews() throws Exception {
        for (String q : List.of("mutation { createReview(request: {productId: 30, rating: 5, comment: \"x\"}) { id } }",
                "mutation { updateReview(request: {reviewId: 200, rating: 1}) { id } }",
                "mutation { deleteReview(reviewId: 200) }")) {
            assertTrue(denied(post(q, null)), q);
        }
        verifyNoInteractions(reviewService);
    }

    @Test
    void moderationIsAdminOnly() throws Exception {
        String q = "mutation { moderateDeleteReview(reviewId: 200) }";
        for (String role : List.of("BUYER", "SELLER")) {
            assertTrue(denied(post(q, token(role))), role);
        }
        assertTrue(denied(post(q, null)));
        verifyNoInteractions(reviewService);

        when(reviewService.moderateDeleteReview(200L)).thenReturn(true);
        JsonNode admin = post(q, token("ADMIN"));
        assertFalse(denied(admin), admin.toString());
        assertTrue(admin.at("/data/moderateDeleteReview").asBoolean());
        verify(reviewService).moderateDeleteReview(200L);
    }

    @Test
    void reviewsRemainPubliclyReadable() throws Exception {
        when(reviewService.findByProductIdOrderByCreatedAtDesc(30L)).thenReturn(List.of());
        JsonNode body = post("{ reviewsByProduct(productId: 30) { id } }", null);
        assertFalse(body.hasNonNull("errors"), body.toString());
    }
}
