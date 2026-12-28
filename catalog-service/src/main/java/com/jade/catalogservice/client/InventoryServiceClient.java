package com.jade.catalogservice.client;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls inventory-service to create and update product stock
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
            InternalServiceTokens internalServiceTokens,
            @Value("${services.inventory-service.url}") String baseUrl) {
        // create HTTP client using inventory-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "inventory-service")) // signed service identity
                .build();
    }

    /**
     * Creates initial inventory rows when a new product is added
     */
    public void createInventory(Long productId, Integer quantity) {
        // send POST request to inventory-service
        webClient.post()
                .uri("/internal/inventory") // internal endpoint to create stock
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .bodyValue(new CreateInventoryRequest(productId, quantity)) // product id and starting quantity
                .retrieve() // execute request and read response status
                .toBodilessEntity() // ignore response body
                .block(); // wait for HTTP call to finish
    }

    /**
     * Updates available stock quantity for an existing product
     */
    public void updateAvailableQuantity(Long productId, Integer quantity) {
        // send PUT request to inventory-service
        webClient.put()
                .uri("/internal/inventory/{productId}", productId) // target product to update
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .bodyValue(new UpdateQuantityRequest(quantity)) // new available quantity
                .retrieve() // execute request and read response status
                .toBodilessEntity() // ignore response body
                .block(); // wait for HTTP call to finish
    }

    /**
     * Sellable units per product as inventory-service currently has them
     */
    public Map<Long, Integer> getSellableQuantities(List<Long> productIds) {
        Availability response = webClient.post()
                .uri("/internal/inventory/availability")
                .headers(headers -> applyAuth(headers))
                .bodyValue(new AvailabilityRequest(productIds))
                .retrieve()
                .bodyToMono(Availability.class)
                .block(Duration.ofSeconds(3));
        return response == null || response.quantities() == null ? Map.of() : response.quantities();
    }

    /**
     * Copies the Authorization header from the current request into the outbound
     * HTTP call
     */
    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming catalog-service request
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        // attach JWT only when the current request is authenticated
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }

    private record AvailabilityRequest(List<Long> productIds) {
    }

    private record Availability(Map<Long, Integer> quantities) {
    }

    // request body for creating inventory
    private record CreateInventoryRequest(Long productId, Integer quantity) {
    }

    // request body for updating available quantity
    private record UpdateQuantityRequest(Integer quantity) {
    }
}
