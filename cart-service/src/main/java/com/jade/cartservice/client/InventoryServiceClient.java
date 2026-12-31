package com.jade.cartservice.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import com.jade.cartservice.exception.ProductOutOfStockException;
import com.jade.cartservice.exception.ResourceNotFoundException;

/**
 * HTTP client that calls inventory-service to validate stock before cart
 * changes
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
            InternalServiceTokens internalServiceTokens,
            @Value("${services.inventory-service.url}") String baseUrl) {
        // create HTTP client using inventory-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "inventory-service")) // signed service identity
                .build();
    }

    /**
     * Checks that enough stock exists for the requested product quantity
     */
    public void validateAvailableStock(Long productId, Integer quantity) {
        try {
            // send POST request to inventory-service
            webClient.post()
                    .uri("/internal/inventory/validate") // internal stock validation endpoint
                    .headers(headers -> applyAuth(headers)) // forward JWT from current request
                    .bodyValue(new ValidateStockRequest(productId, quantity)) // product id and requested quantity
                    .retrieve() // execute request and read response status
                    .toBodilessEntity() // ignore response body
                    .block(); // wait for HTTP call to finish
        } catch (WebClientResponseException.Conflict e) {
            // no cause attached: the buyer is told about the stock, not that a service refused a call
            throw new ProductOutOfStockException("Not enough stock for product id: " + productId);
        } catch (WebClientResponseException.NotFound e) {
            throw new ResourceNotFoundException("Product is no longer available: " + productId);
        }
    }

    /**
     * Copies the Authorization header from the current request into the outbound
     * HTTP call
     */
    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming cart-service request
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
