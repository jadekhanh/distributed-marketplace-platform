package com.jade.sellerservice.client;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls catalog-service to load products owned by a seller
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
            @Value("${services.catalog-service.url}") String baseUrl) {
        // create HTTP client using catalog-service URL from application.yml
        this.webClient = webClientBuilder.baseUrl(baseUrl).build();
    }

    /**
     * Fetches all products listed by the given seller profile id
     */
    public List<ProductSummaryDto> getProductsBySeller(Long sellerId) {
        // send GET request to catalog-service
        return webClient.get()
                .uri("/internal/products/by-seller/{sellerId}", sellerId) // products for one seller
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToFlux(ProductSummaryDto.class) // map JSON array items to DTOs
                .collectList() // collect stream into a List
                .block(); // wait for HTTP call to finish
    }

    /**
     * Copies the Authorization header from the current request into the outbound
     * HTTP call
     */
    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming seller-service request
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        // attach JWT only when the current request is authenticated
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }

    // product summary fields shown on the seller dashboard
    public record ProductSummaryDto(Long id, String name, BigDecimal price, Integer quantity) {
    }
}
