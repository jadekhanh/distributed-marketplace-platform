package com.jade.internalauth.http;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.Optional;

import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/** What a failed service-to-service call means for the caller. */
public enum RemoteFailure {

    /** No connection was obtained, so the request was never sent. */
    CONNECT_FAILED("A required service is temporarily unavailable. Please try again."),
    /** A read got no answer in time. */
    TIMEOUT("A required service did not respond in time. Please try again."),
    /** The downstream service refused the request (4xx): a decision, not an outage. */
    REJECTED("The request was rejected by a required service."),
    /** The downstream service failed or the connection broke during a read. */
    UNAVAILABLE("A required service is temporarily unavailable. Please try again."),
    /** A write may or may not have been applied. */
    OUTCOME_UNKNOWN("The result of this operation is unknown. Check the current state before trying again.");

    private final String message;

    RemoteFailure(String message) {
        this.message = message;
    }

    /** Safe to show to an API client: names no host, path or downstream detail. */
    public String message() {
        return message;
    }

    /** Empty when the exception did not come from a remote call. */
    public static Optional<RemoteFailure> classify(Throwable failure) {
        WebClientRequestException request = null;
        WebClientResponseException response = null;
        for (Throwable t = failure; t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof WebClientRequestException e) {
                request = e;
            } else if (t instanceof WebClientResponseException e) {
                response = e;
            }
        }
        if (response != null) {
            if (response.getStatusCode().is4xxClientError()) {
                return Optional.of(REJECTED);
            }
            HttpMethod method = response.getRequest() == null ? null : response.getRequest().getMethod();
            String path = response.getRequest() == null ? "" : response.getRequest().getURI().getPath();
            return Optional.of(isRead(method, path) ? UNAVAILABLE : OUTCOME_UNKNOWN);
        }
        if (request == null) {
            return Optional.empty();
        }
        if (neverSent(request)) {
            return Optional.of(CONNECT_FAILED);
        }
        if (!isRead(request.getMethod(), request.getUri().getPath())) {
            return Optional.of(OUTCOME_UNKNOWN);
        }
        return Optional.of(timedOut(request) ? TIMEOUT : UNAVAILABLE);
    }

    private static boolean neverSent(Throwable failure) {
        for (Throwable t = failure; t != null && t != t.getCause(); t = t.getCause()) {
            // ConnectException includes Netty's ConnectTimeoutException
            if (t instanceof ConnectException || t instanceof UnknownHostException
                    || t.getClass().getSimpleName().startsWith("PoolAcquire")) {
                return true;
            }
        }
        return false;
    }

    private static boolean timedOut(Throwable failure) {
        for (Throwable t = failure; t != null && t != t.getCause(); t = t.getCause()) {
            if (t.getClass().getSimpleName().endsWith("TimeoutException")) {
                return true;
            }
        }
        return false;
    }

    /** The two internal POST lookups change nothing, so they are reads like GET. */
    private static boolean isRead(HttpMethod method, String path) {
        return HttpMethod.GET.equals(method)
                || HttpMethod.POST.equals(method) && ("/internal/inventory/validate".equals(path)
                        || "/internal/inventory/availability".equals(path));
    }
}
