package com.jade.marketplace.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls inventory-service to validate stock during checkout
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class InventoryServiceClient {

    // WebClient configured with inventory-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at inventory-service
     */
    public InventoryServiceClient(WebClient.Builder webClientBuilder,
            @Value("${services.inventory-service.url}") String baseUrl) {
        // create HTTP client using inventory-service URL from application.yml
        this.webClient = webClientBuilder.baseUrl(baseUrl).build();
    }

    /**
     * Checks that enough stock exists before an order is placed
     */
    public void validateAvailableStock(Long productId, Integer quantity) {
        // send POST request to inventory-service
        webClient.post()
                .uri("/internal/inventory/validate") // internal stock validation endpoint
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .bodyValue(new ValidateStockRequest(productId, quantity)) // product id and requested quantity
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

    // request body for stock validation
    private record ValidateStockRequest(Long productId, Integer quantity) {
    }
}
