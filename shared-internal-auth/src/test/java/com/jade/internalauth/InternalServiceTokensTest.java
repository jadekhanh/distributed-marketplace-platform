package com.jade.internalauth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** Synthetic keys only. */
class InternalServiceTokensTest {

    static final String ORDER_KEY = "test-only-synthetic-order-service-key-0123456789";
    static final String CART_KEY = "test-only-synthetic-cart-service-key-0123456789";
    static final String USER_JWT_SECRET = "test-only-synthetic-user-jwt-secret-0123456789";

    static InternalAuthProperties props(String name, String signingKey, Map<String, String> callers) {
        InternalAuthProperties p = new InternalAuthProperties();
        p.setServiceName(name);
        p.setSigningKey(signingKey);
        p.setCallers(new java.util.LinkedHashMap<>(callers));
        return p;
    }

    static InternalServiceTokens order() {
        return new InternalServiceTokens(props("order-service", ORDER_KEY, Map.of()), USER_JWT_SECRET);
    }

    static InternalServiceTokens inventory() {
        return new InternalServiceTokens(
                props("inventory-service", null, Map.of("order-service", ORDER_KEY, "cart-service", CART_KEY)),
                USER_JWT_SECRET);
    }

    @Test
    void validTokenIdentifiesTheCaller() {
        assertEquals(Optional.of("order-service"), inventory().verify(order().issue("inventory-service")));
    }

    @Test
    void tokenForAnotherAudienceIsRejected() {
        assertTrue(inventory().verify(order().issue("payment-service")).isEmpty());
    }

    @Test
    void tokenSignedWithTheWrongKeyIsRejected() {
        var cartPretendingToBeOrder = new InternalServiceTokens(props("order-service", CART_KEY, Map.of()),
                USER_JWT_SECRET);
        assertTrue(inventory().verify(cartPretendingToBeOrder.issue("inventory-service")).isEmpty());
    }

    @Test
    void callerNotConfiguredOnTheReceiverIsRejected() {
        var catalog = new InternalServiceTokens(
                props("catalog-service", "test-only-synthetic-catalog-service-key-0123456789", Map.of()),
                USER_JWT_SECRET);
        assertTrue(inventory().verify(catalog.issue("inventory-service")).isEmpty());
    }

    @Test
    void issuerClaimMustMatchTheKeyOwner() {
        // signed with the real cart key, but claims to be the order service
        String forged = Jwts.builder().header().keyId("cart-service").and().issuer("order-service")
                .subject("order-service").audience().add("inventory-service").and()
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(CART_KEY.getBytes(StandardCharsets.UTF_8))).compact();
        assertTrue(inventory().verify(forged).isEmpty());
    }

    @Test
    void expiredTokenIsRejected() {
        String expired = Jwts.builder().header().keyId("order-service").and().issuer("order-service")
                .subject("order-service").audience().add("inventory-service").and()
                .expiration(Date.from(Instant.now().minusSeconds(5)))
                .signWith(Keys.hmacShaKeyFor(ORDER_KEY.getBytes(StandardCharsets.UTF_8))).compact();
        assertTrue(inventory().verify(expired).isEmpty());
    }

    @Test
    void tamperedAndGarbageTokensAreRejected() {
        String token = order().issue("inventory-service");
        String tampered = token.substring(0, token.length() - 3) + (token.endsWith("AAA") ? "BBB" : "AAA");
        assertTrue(inventory().verify(tampered).isEmpty());
        assertTrue(inventory().verify("not-a-jwt").isEmpty());
        assertTrue(inventory().verify("").isEmpty());
        assertTrue(inventory().verify(null).isEmpty());
    }

    @Test
    void unsignedTokenIsRejected() {
        String unsigned = Jwts.builder().header().keyId("order-service").and().issuer("order-service")
                .subject("order-service").audience().add("inventory-service").and()
                .expiration(Date.from(Instant.now().plusSeconds(60))).compact();
        assertTrue(inventory().verify(unsigned).isEmpty());
    }

    @Test
    void anEndUserJwtIsNotAServiceToken() {
        String userJwt = Jwts.builder().subject("buyer@example.test").claim("userId", 1)
                .claim("roles", java.util.List.of("ROLE_ADMIN"))
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(USER_JWT_SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertTrue(inventory().verify(userJwt).isEmpty());
    }

    @Test
    void aServiceWithoutCallersAcceptsNothing() {
        var closed = new InternalServiceTokens(props("payment-service", null, Map.of()), USER_JWT_SECRET);
        assertTrue(closed.verify(order().issue("payment-service")).isEmpty());
    }

    @Test
    void aServiceWithoutASigningKeyCannotIssueTokens() {
        var noKey = inventory();
        assertFalse(noKey.canIssue());
        assertThrows(IllegalStateException.class, () -> noKey.issue("payment-service"));
    }

    // ---- fail-safe configuration ----

    @Test
    void startupFailsWhenAServiceThatCallsOthersHasNoSigningKey() {
        InternalAuthProperties p = props("order-service", "", Map.of());
        p.setRequireSigningKey(true);
        var ex = assertThrows(IllegalStateException.class, () -> new InternalServiceTokens(p, USER_JWT_SECRET));
        assertTrue(ex.getMessage().contains("INTERNAL_AUTH_SIGNING_KEY"));
    }

    @Test
    void startupFailsForADeclaredCallerWithABlankKey() {
        assertThrows(IllegalStateException.class, () -> new InternalServiceTokens(
                props("inventory-service", null, Map.of("order-service", "")), USER_JWT_SECRET));
    }

    @Test
    void startupFailsForShortKeys() {
        assertThrows(IllegalStateException.class, () -> new InternalServiceTokens(
                props("order-service", "too-short", Map.of()), USER_JWT_SECRET));
        assertThrows(IllegalStateException.class, () -> new InternalServiceTokens(
                props("inventory-service", null, Map.of("order-service", "too-short")), USER_JWT_SECRET));
    }

    @Test
    void startupFailsWhenAServiceKeyEqualsTheEndUserJwtSecret() {
        assertThrows(IllegalStateException.class, () -> new InternalServiceTokens(
                props("order-service", USER_JWT_SECRET, Map.of()), USER_JWT_SECRET));
    }

    @Test
    void startupFailsWithoutAServiceName() {
        assertThrows(IllegalStateException.class,
                () -> new InternalServiceTokens(props(" ", ORDER_KEY, Map.of()), USER_JWT_SECRET));
    }

    @Test
    void tokenLifetimeIsShort() {
        String token = order().issue("inventory-service");
        var claims = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(ORDER_KEY.getBytes(StandardCharsets.UTF_8))).build()
                .parseSignedClaims(token).getPayload();
        long seconds = (claims.getExpiration().getTime() - claims.getIssuedAt().getTime()) / 1000;
        assertTrue(seconds <= 60 && seconds > 0, "ttl was " + seconds);
    }
}
