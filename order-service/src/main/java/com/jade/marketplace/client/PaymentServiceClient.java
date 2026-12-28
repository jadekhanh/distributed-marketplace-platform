package com.jade.marketplace.client;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls payment-service to load payment details for orders
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class PaymentServiceClient {

    // WebClient configured with payment-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at payment-service
     */
    public PaymentServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.payment-service.url}") String baseUrl) {
        // create HTTP client using payment-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "payment-service")) // signed service identity
                .build();
    }

    /**
     * Loads a payment record by its payment id
     */
    public PaymentDto getPayment(Long paymentId) {
        // send GET request to payment-service
        return webClient.get()
                .uri("/internal/payments/{paymentId}", paymentId) // internal payment lookup by id
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToMono(PaymentDto.class) // map JSON to payment DTO
                .block(); // wait for HTTP call to finish
    }

    /**
     * Loads the payment linked to a specific order id
     */
    public PaymentDto getPaymentByOrderId(Long orderId) {
        // send GET request to payment-service
        return webClient.get()
                .uri("/internal/payments/by-order/{orderId}", orderId) // internal payment lookup by order
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToMono(PaymentDto.class) // map JSON to payment DTO
                .block(); // wait for HTTP call to finish
    }

    /**
     * Loads all failed payments for admin visibility
     */
    public java.util.List<PaymentDto> getFailedPayments() {
        // send GET request to payment-service
        return webClient.get()
                .uri("/internal/payments/failed") // admin endpoint for failed payments
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToFlux(PaymentDto.class) // map JSON array to payment DTOs
                .collectList() // collect streamed results into a list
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
