package com.jade.sellerservice.client;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;

import com.jade.internalauth.InternalServiceTokens;
import com.jade.internalauth.ServiceAuthExchangeFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP client that calls order-service to load orders for a seller dashboard
 * 
 * ServiceClient = Client that makes HTTP calls to other services
 * uri = base URL of the service to call
 * internal = endpoint is internal to the service, different from the public API
 * to the client
 */
@Component
public class OrderServiceClient {

    // WebClient configured with order-service base URL
    private final WebClient webClient;

    /**
     * Builds a WebClient pointing at order-service
     */
    public OrderServiceClient(WebClient.Builder webClientBuilder,
            InternalServiceTokens internalServiceTokens,
            @Value("${services.order-service.url}") String baseUrl) {
        // create HTTP client using order-service URL from application.yml
        // clone: the builder bean may be shared; the filter must stay specific to this target
        this.webClient = webClientBuilder.clone().baseUrl(baseUrl)
                .filter(ServiceAuthExchangeFilter.forAudience(internalServiceTokens, "order-service")) // signed service identity
                .build();
    }

    /**
     * Fetches all orders that contain items sold by the given seller profile
     */
    public List<SellerOrderDto> getOrdersBySeller(Long sellerProfileId) {
        // send GET request to order-service
        return webClient.get()
                .uri("/internal/orders/by-seller/{sellerProfileId}", sellerProfileId) // orders for one seller
                .headers(headers -> applyAuth(headers)) // forward JWT from current request
                .retrieve() // execute request and read response body
                .bodyToFlux(SellerOrderDto.class) // map JSON array items to DTOs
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

    // order summary returned for seller dashboard views
    public record SellerOrderDto(
            Long id,
            String status,
            // this seller's own progress; null from an order-service that does not send it
            String fulfillmentStatus,
            LocalDateTime createdAt,
            List<SellerOrderItemDto> items) {
    }

    // one line item within a seller order
    public record SellerOrderItemDto(
            Long productId,
            String productName,
            Long sellerProfileId,
            Integer quantity,
            BigDecimal unitPrice) {

        /**
         * Calculates line total as unit price times quantity
         */
        public BigDecimal getItemSubtotal() {
            // multiply price by quantity for this line item
            return unitPrice.multiply(BigDecimal.valueOf(quantity));
        }
    }
}
