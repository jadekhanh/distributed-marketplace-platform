package com.jade.internalauth;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKey;

import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.LocatorAdapter;
import io.jsonwebtoken.security.Keys;

/**
 * Issues and verifies short-lived service tokens (HMAC-signed JWTs, via jjwt).
 *
 * <ul>
 * <li>issuer / subject = calling service, audience = target service</li>
 * <li>the JWS "kid" header names the caller so the verifier can pick that
 * caller's key; the key must verify the signature and the issuer claim must
 * equal the kid, so a caller cannot claim another service's identity without
 * that service's key</li>
 * <li>a token for one audience is rejected by every other service</li>
 * </ul>
 */
public class InternalServiceTokens {

    private final String serviceName;
    private final SecretKey signingKey;
    private final long ttlSeconds;
    private final Map<String, SecretKey> callerKeys = new ConcurrentHashMap<>();

    public InternalServiceTokens(InternalAuthProperties properties, String userJwtSecret) {
        this.serviceName = properties.getServiceName();
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalStateException(
                    "internal-auth.service-name must be set; refusing to start");
        }
        this.ttlSeconds = properties.getTokenTtlSeconds();
        if (ttlSeconds < 1 || ttlSeconds > 300) {
            throw new IllegalStateException(
                    "internal-auth.token-ttl-seconds must be between 1 and 300; refusing to start");
        }

        String signing = properties.getSigningKey();
        if (signing == null || signing.isBlank()) {
            if (properties.isRequireSigningKey()) {
                throw new IllegalStateException(
                        "internal-auth.signing-key (INTERNAL_AUTH_SIGNING_KEY) must be set because "
                                + serviceName + " calls other services; refusing to start");
            }
            this.signingKey = null;
        } else {
            this.signingKey = toKey("internal-auth.signing-key", signing, userJwtSecret);
        }

        properties.getCallers().forEach((caller, key) -> {
            if (key == null || key.isBlank()) {
                throw new IllegalStateException("internal-auth.callers." + caller
                        + " must be set to a non-blank key (declared callers are not optional); refusing to start");
            }
            callerKeys.put(caller, toKey("internal-auth.callers." + caller, key, userJwtSecret));
        });
    }

    private static SecretKey toKey(String property, String value, String userJwtSecret) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException(property + " must be at least 32 bytes long; refusing to start");
        }
        if (value.equals(userJwtSecret)) {
            throw new IllegalStateException(property
                    + " must differ from the end-user JWT secret; refusing to start");
        }
        return Keys.hmacShaKeyFor(bytes);
    }

    public String serviceName() {
        return serviceName;
    }

    public boolean canIssue() {
        return signingKey != null;
    }

    /** Creates a token authorising this service to call {@code audience}. */
    public String issue(String audience) {
        if (signingKey == null) {
            throw new IllegalStateException(
                    "internal service authentication is not configured (no signing key); refusing to call "
                            + audience);
        }
        Instant now = Instant.now();
        return Jwts.builder()
                .header().keyId(serviceName).and()
                .issuer(serviceName)
                .subject(serviceName)
                .audience().add(audience).and()
                .id(UUID.randomUUID().toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(signingKey)
                .compact();
    }

    /**
     * Verifies a token presented to this service. Returns the verified caller name,
     * or empty for any invalid, expired, mis-addressed or unknown-caller token.
     */
    public Optional<String> verify(String token) {
        if (callerKeys.isEmpty() || token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            var jws = Jwts.parser()
                    .keyLocator(new LocatorAdapter<Key>() {
                        @Override
                        protected Key locate(JwsHeader header) {
                            String kid = header.getKeyId();
                            Key key = kid == null ? null : callerKeys.get(kid);
                            if (key == null) {
                                throw new JwtException("unknown service caller");
                            }
                            return key;
                        }
                    })
                    .requireAudience(serviceName)
                    .build()
                    .parseSignedClaims(token);
            String kid = jws.getHeader().getKeyId();
            if (kid == null || !kid.equals(jws.getPayload().getIssuer())
                    || !kid.equals(jws.getPayload().getSubject())) {
                return Optional.empty();
            }
            return Optional.of(kid);
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
