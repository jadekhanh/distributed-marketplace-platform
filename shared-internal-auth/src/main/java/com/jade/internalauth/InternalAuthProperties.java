package com.jade.internalauth;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for service-to-service authentication.
 *
 * <pre>
 * internal-auth:
 *   service-name: order-service            # this service's identity (not secret)
 *   signing-key: ${INTERNAL_AUTH_SIGNING_KEY:}   # key this service signs outbound tokens with
 *   require-signing-key: true              # service makes outbound internal calls
 *   callers:                               # services allowed to call this service's /internal/**
 *     seller-service: ${INTERNAL_AUTH_KEY_SELLER_SERVICE:}
 * </pre>
 *
 * Keys are never defaulted. A blank key for a declared caller, or a blank
 * signing key when one is required, stops the application from starting.
 */
@ConfigurationProperties(prefix = "internal-auth")
public class InternalAuthProperties {

    /** Identity of this service, used as issuer of outbound tokens and audience of inbound ones. */
    private String serviceName;

    /** HMAC key this service signs outbound service tokens with. */
    private String signingKey;

    /** When true, startup fails if signingKey is blank (service makes outbound internal calls). */
    private boolean requireSigningKey = false;

    /** Lifetime of an outbound token, in seconds. */
    private long tokenTtlSeconds = 60;

    /** Allowed inbound callers: caller service name to its HMAC verification key. */
    private Map<String, String> callers = new LinkedHashMap<>();

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getSigningKey() {
        return signingKey;
    }

    public void setSigningKey(String signingKey) {
        this.signingKey = signingKey;
    }

    public boolean isRequireSigningKey() {
        return requireSigningKey;
    }

    public void setRequireSigningKey(boolean requireSigningKey) {
        this.requireSigningKey = requireSigningKey;
    }

    public long getTokenTtlSeconds() {
        return tokenTtlSeconds;
    }

    public void setTokenTtlSeconds(long tokenTtlSeconds) {
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    public Map<String, String> getCallers() {
        return callers;
    }

    public void setCallers(Map<String, String> callers) {
        this.callers = callers;
    }
}
