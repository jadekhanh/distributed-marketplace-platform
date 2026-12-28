package com.jade.catalogservice.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls seller-service to load the current user's seller
 * profile
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class SellerServiceClient {

    // WebClient configured with seller-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at seller-service
     */
    public SellerServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.seller-service.url}") String baseUrl) {
        // create HTTP client using seller-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "seller-service")) // signed service identity
                .build();
    }

    /**
     * Fetches the seller profile for the currently logged-in user
     */
    public SellerProfileDto getMySellerProfile() {
        return webClient.get()
                .uri("/internal/sellers/me") // internal endpoint for current seller
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToMono(SellerProfileDto.class) // map JSON to seller profile DTO
                .block(); // wait for HTTP call to finish
    }

    /**
     * Fetches a seller profile by id for catalog visibility checks
     */
    public SellerProfileDto getSellerProfile(Long sellerProfileId) {
        return webClient.get()
                .uri("/internal/sellers/{id}", sellerProfileId) // internal seller lookup by profile id
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToMono(SellerProfileDto.class) // map JSON to seller profile DTO
                .block(); // wait for HTTP call to finish
    }

    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming catalog-service request
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        // attach JWT only when the current request is authenticated
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }

    // seller profile fields returned by seller-service
    public record SellerProfileDto(Long id, Long userId, String storeName, boolean active) {
    }
}
