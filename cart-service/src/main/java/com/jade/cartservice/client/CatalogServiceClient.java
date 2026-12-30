package com.jade.cartservice.client;

import java.math.BigDecimal;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.cartservice.exception.ResourceNotFoundException;

/**
 * HTTP client that calls catalog-service to load product details for cart items
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class CatalogServiceClient {

    // WebClient configured with catalog-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at catalog-service
     */
    public CatalogServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.catalog-service.url}") String baseUrl) {
        // create HTTP client using catalog-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "catalog-service")) // signed service identity
                .build();
    }

    /**
     * Loads one product by id for price and seller validation
     */
    public ProductDto getProduct(Long productId) {
        try {
            return webClient.get()
                    .uri("/internal/products/{id}", productId) // internal product lookup by id
                    .headers(headers -> applyAuth(headers)) // forward JWT from current request
                    .retrieve() // execute request and read response body
                    .bodyToMono(ProductDto.class) // map JSON to product DTO
                    .block(); // wait for HTTP call to finish
        } catch (WebClientResponseException.NotFound e) {
            // no cause attached: the buyer is told about the product, not that a service refused a call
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

    // product fields needed when adding or updating cart items
    public record ProductDto(Long id, String name, BigDecimal price, Long sellerProfileId) {
    }
}
