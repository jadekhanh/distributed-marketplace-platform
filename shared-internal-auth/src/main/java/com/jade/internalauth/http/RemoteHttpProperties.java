package com.jade.internalauth.http;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bounds for every service-to-service HTTP call. Override with REMOTE_HTTP_CONNECT_TIMEOUT,
 * REMOTE_HTTP_RESPONSE_TIMEOUT, REMOTE_HTTP_POOL_ACQUIRE_TIMEOUT and REMOTE_HTTP_MAX_CONNECTIONS.
 */
@ConfigurationProperties(prefix = "remote-http")
public record RemoteHttpProperties(Duration connectTimeout, Duration responseTimeout, Duration poolAcquireTimeout,
        Integer maxConnections) {

    public RemoteHttpProperties {
        connectTimeout = positive(connectTimeout, Duration.ofSeconds(2), "connect-timeout");
        responseTimeout = positive(responseTimeout, Duration.ofSeconds(5), "response-timeout");
        poolAcquireTimeout = positive(poolAcquireTimeout, Duration.ofSeconds(2), "pool-acquire-timeout");
        maxConnections = maxConnections == null ? 50 : maxConnections;
        if (maxConnections < 1) {
            throw new IllegalArgumentException("remote-http.max-connections must be at least 1");
        }
    }

    private static Duration positive(Duration value, Duration fallback, String name) {
        if (value == null) {
            return fallback;
        }
        if (value.toMillis() < 1) {
            throw new IllegalArgumentException("remote-http." + name + " must be at least 1ms");
        }
        return value;
    }
}
