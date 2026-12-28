package com.jade.reviewservice.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls seller-service to load seller profile details for
 * reviews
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
     * Loads a seller profile by id for review display or validation
     */
    public SellerProfileDto getSellerProfile(Long sellerProfileId) {
        // send GET request to seller-service
        return webClient.get()
                .uri("/internal/sellers/{id}", sellerProfileId) // internal seller lookup by profile id
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToMono(SellerProfileDto.class) // map JSON to seller profile DTO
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

    // seller profile fields returned by seller-service
    public record SellerProfileDto(Long id, Long userId, String storeName, boolean active) {
    }
}
