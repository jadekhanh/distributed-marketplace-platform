package com.jade.sellerservice.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls auth-service internal APIs for seller role changes
 */
@Component
public class AuthServiceClient {

    // WebClient configured with auth-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at auth-service
     */
    public AuthServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.auth-service.url}") String baseUrl) {
        // create HTTP client using auth-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "auth-service")) // signed service identity
                .build();
    }

    /**
     * Grants the SELLER role to the currently logged-in user in auth-service
     */
    public void addSellerRole() {
        // send POST request to auth-service
        webClient.post()
                .uri("/internal/users/me/roles/seller") // internal endpoint for adding SELLER role
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response status
                .toBodilessEntity() // ignore response body
                .block(); // wait for HTTP call to finish
    }

    /**
     * Removes the SELLER role from the currently logged-in user in auth-service
     */
    public void removeSellerRole() {
        // send DELETE request to auth-service
        webClient.delete()
                .uri("/internal/users/me/roles/seller") // internal endpoint for removing SELLER role
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response status
                .toBodilessEntity() // ignore response body
                .block(); // wait for HTTP call to finish
    }

    /**
     * Removes the SELLER role from a user by id when an admin deactivates a seller
     */
    public void removeSellerRoleForUser(Long userId) {
        // send DELETE request to auth-service
        webClient.delete()
                .uri("/internal/users/{userId}/roles/seller", userId) // admin endpoint to remove SELLER role
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response status
                .toBodilessEntity() // ignore response body
                .block(); // wait for HTTP call to finish
    }

    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        // read Bearer token from the incoming seller-service request
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        // attach JWT only when the current request is authenticated
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }
}
