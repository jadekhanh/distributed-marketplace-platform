package com.jade.catalogservice.security;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.jade.catalogservice.user.Role;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Validates JWTs issued by auth-service and converts token claims into an
 * AuthenticatedUser
 */
@Service
public class JwtService {

    @Value("${jwt.secret}")
    private String jwtSecret;

    /**
     * Builds the secret key used to verify JWT signatures
     */
    private SecretKey getSigningKey() {
        return Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Returns true when the token signature is valid and the token has not expired
     */
    public boolean isTokenValid(String token) {
        return !isTokenExpired(token);
    }

    /**
     * Reads user id, email, and roles from the JWT for Spring Security and returns
     * an AuthenticatedUser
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