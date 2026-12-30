package com.jade.marketplace.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.marketplace.exception.ValidationException;

/**
 * HTTP client that calls cart-service to read and clear the buyer's cart at
 * checkout
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class CartServiceClient {

    // WebClient configured with cart-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at cart-service
     */
    public CartServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.cart-service.url}") String baseUrl) {
        // create HTTP client using cart-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "cart-service")) // signed service identity
                .build();
    }

    /**
     * Loads the current user's shopping cart before placing an order
     */
    public CartDto getMyCart() {
        try {
            return webClient.get()
                    .uri("/internal/carts/me") // internal endpoint for current user's cart
                    .headers(headers -> applyAuth(headers)) // forward JWT from current request
                    .retrieve() // execute request and read response body
                    .bodyToMono(CartDto.class) // map JSON to cart DTO
                    .block(); // wait for HTTP call to finish
        } catch (WebClientResponseException.Conflict e) {
            // no cause attached: the buyer is told about the cart, not that a service refused a call
            throw new ValidationException(
                    "A product in your cart is no longer available. Remove it and try again.");
        }
    }

    /**
     * Empties the current user's cart after a successful checkout
     */
    public void clearMyCart() {
        // send DELETE request to cart-service
        webClient.delete()
                .uri("/internal/carts/me") // internal endpoint to clear current user's cart
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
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
}
