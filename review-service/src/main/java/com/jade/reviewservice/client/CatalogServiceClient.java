package com.jade.reviewservice.client;

import java.math.BigDecimal;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls catalog-service to load product details for reviews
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
     * Loads one product by id to verify it exists before creating a review
     */
    public ProductDto getProduct(Long productId) {
        // send GET request to catalog-service
        return webClient.get()
                .uri("/internal/products/{id}", productId) // internal product lookup by id
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToMono(ProductDto.class) // map JSON to product DTO
                .block(); // wait for HTTP call to finish
    }

    /**
     * Copies the Authorization header from the current request into the outbound
     * HTTP call
     */
    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming review-service request
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        // attach JWT only when the current request is authenticated
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }

    // product fields returned when validating a review target
    public record ProductDto(Long id, String name, BigDecimal price, Integer quantity, Long sellerProfileId) {
    }
}
