package com.jade.marketplace.security;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Date;
import java.util.List;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;

import com.jade.marketplace.user.Role;

import jakarta.annotation.PostConstruct;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Creates and validates JWTs for order-service using the same secret as
 * auth-service
 */
@Service
public class JwtService {

    @Value("${jwt.secret}")
    private String jwtSecret;

    /**
     * Fails startup when the JWT signing secret is missing, blank, or too short
     * for HS256 (minimum 32 bytes)
     */
    @PostConstruct
    void validateJwtSecret() {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException(
                    "jwt.secret (JWT_SECRET) must be set to a non-blank value; refusing to start");
        }
        if (jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "jwt.secret (JWT_SECRET) must be at least 32 bytes long for HS256; refusing to start");
        }
    }

    @Value("${jwt.expiration-ms}")
    private long jwtExpirationMs;

    /**
     * Builds the secret key used to sign and verify JWT signatures
     */
    private SecretKey getSigningKey() {
        return Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Generates a JWT for tests or local use with email, user id, and roles
     */
    public String generateToken(String email, Long userId, Collection<? extends GrantedAuthority> authorities) {
        List<String> roles = authorities.stream().map(GrantedAuthority::getAuthority).toList();
        Date now = new Date();
        Date expiration = new Date(now.getTime() + jwtExpirationMs);
        return Jwts.builder()
                .subject(email) // store user email as the token subject
                .claim("userId", userId) // store user id for order ownership checks
                .claim("roles", roles) // store ROLE_BUYER, ROLE_SELLER, etc.
                .issuedAt(now) // record when the token was created
                .expiration(expiration) // set when the token expires
                .signWith(getSigningKey()) // sign the token so it cannot be tampered with
                .compact(); // build the final JWT string
    }

    /**
     * Reads the email stored in the token subject
     */
    public String extractEmail(String token) {
        return extractClaims(token).getSubject();
    }

    /**
     * Reads the user id claim from the token
     */
    public Long extractUserId(String token) {
        Number userId = extractClaims(token).get("userId", Number.class);
        if (userId == null) {
            throw new IllegalArgumentException("JWT is missing userId claim");
        }
        return userId.longValue();
    }

    /**
     * Converts JWT claims into an AuthenticatedUser for Spring Security
     */
    public AuthenticatedUser toAuthenticatedUser(String token) {
        Claims claims = extractClaims(token);
        String email = claims.getSubject();
        Long userId = claims.get("userId", Number.class).longValue();
        List<String> roleNames = claims.get("roles", List.class);
        List<Role> roles = roleNames.stream()
                .map(name -> Role.valueOf(name.replace("ROLE_", "")))
                .toList();
        return new AuthenticatedUser(userId, email, roles);
    }

    /**
     * Returns true when the token signature is valid and the token has not expired
     */
    public boolean isTokenValid(String token) {
        return !isTokenExpired(token);
    }

    /**
     * Returns true when the token expiration time is before now
     */
    private boolean isTokenExpired(String token) {
        return extractClaims(token).getExpiration().before(new Date());
    }

    /**
     * Parses and verifies the JWT, then returns its claims payload
     */
    private Claims extractClaims(String token) {
        return Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload();
    }
}
