package com.jade.marketplace.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls notification-service to create user notifications
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class NotificationServiceClient {

    // WebClient configured with notification-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at notification-service
     */
    public NotificationServiceClient(WebClient.Builder webClientBuilder,
            @Value("${services.notification-service.url}") String baseUrl) {
        // create HTTP client using notification-service URL from application.yml
        this.webClient = webClientBuilder.baseUrl(baseUrl).build();
    }

    /**
     * Creates a notification for a user after an order event
     */
    public void createNotificationForUser(Long userId, String type, String message) {
        // send POST request to notification-service
        webClient.post()
                .uri("/internal/notifications") // internal endpoint to create a notification
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .bodyValue(new CreateNotificationRequest(userId, type, message)) // target user and message details
                .retrieve() // execute request and read response status
                .toBodilessEntity() // ignore response body
                .block(); // wait for HTTP call to finish
    }

    /**
     * Copies the Authorization header from the current request into the outbound
     * HTTP call
     */
    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming order-service request
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        // attach JWT only when the current request is authenticated
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }

    // request body for creating a notification
    private record CreateNotificationRequest(Long userId, String type, String message) {
    }
}
