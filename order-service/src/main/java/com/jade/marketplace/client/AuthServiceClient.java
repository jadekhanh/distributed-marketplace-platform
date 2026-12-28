package com.jade.marketplace.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls auth-service to load user details for GraphQL
 * resolution
 */
@Component
public class AuthServiceClient {

    private final WebClient webClient;

    public AuthServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.auth-service.url}") String baseUrl) {
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "auth-service")) // signed service identity
                .build();
    }

    public UserDto getUserById(Long userId) {
        return webClient.get()
                .uri("/internal/users/{id}", userId)
                .headers(headers -> applyAuth(headers))
                .retrieve()
                .bodyToMono(UserDto.class)
                .block();
    }

    private void applyAuth(org.springframework.http.HttpHeaders headers) {
        String authorization = AuthHeaderProvider.getAuthorizationHeader();
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
    }

    public record UserDto(
            Long id,
            String email,
            String firstName,
            String lastName,
            java.util.List<String> roles,
            String createdAt) {
    }
}
