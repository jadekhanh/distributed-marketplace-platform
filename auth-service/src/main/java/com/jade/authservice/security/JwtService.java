package com.jade.authservice.security;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Date;
import java.util.List;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Responsible for creating and validating JWT tokens
 * JWT token payload contains:
 * - user email
 * - user roles
 * - issue timestamp
 * - expiration timestamp
 * 
 * Claims = payload data
 * JWT contains 3 things: HEADER.PAYLOAD.SIGNATURE
 */
@Service
public class JwtService {

    // get JWT secret key string from .env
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

    // get JWT token expiration time from .env
    @Value("${jwt.expiration-ms}")
    private long jwtExpirationMs;

    /**
     * Creates the secret key used to sign and verify JWT tokens
     * The same key is used for:
     * - token creation
     * - token validation
     */
    private SecretKey getSigningKey() {
        return Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Generates a JWT token for an authenticated user
     * Stores:
     * - email as subject
     * - user roles as custom claim
     * - issued timestamp
     * - expiration timestamp
     */
    public String generateToken(String email, Long userId, Collection<? extends GrantedAuthority> authorities) {
        List<String> roles = authorities.stream().map(GrantedAuthority::getAuthority).toList();
        Date now = new Date();
        Date expiration = new Date(now.getTime() + jwtExpirationMs);
        return Jwts.builder()
                .subject(email) // store user email as the token subject
                .claim("userId", userId) // store user id for other services
                .claim("roles", roles) // store ROLE_BUYER, ROLE_SELLER, etc.
                .issuedAt(now) // record when the token was created
                .expiration(expiration) // set when the token expires
                .signWith(getSigningKey()) // sign the token so it cannot be tampered with
                .compact(); // build the final JWT string
    }

    // extract email from the token
    public String extractEmail(String token) {
        return extractClaims(token).getSubject();
    }

    // check if token stores the same email and token is not expired
    public boolean isTokenValid(String token, String email) {
        String tokenEmail = extractEmail(token);
        return tokenEmail.equals(email) && !isTokenExpired(token);
    }

    // check if token is expired: has expiration before today's date
    private boolean isTokenExpired(String token) {
        return extractClaims(token).getExpiration().before(new Date());
    }

    // a JWT token extract function using signing key
    private Claims extractClaims(String token) {
        return Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload();
    }
}