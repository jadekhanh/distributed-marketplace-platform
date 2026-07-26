package com.jade.marketplace.graphql;

import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.stereotype.Controller;

import com.jade.marketplace.client.AuthServiceClient;
import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderItem;
import com.jade.marketplace.user.Role;

/**
 * GraphQL controller — resolves nested fields on Order and OrderItem when the
 * client requests buyer or product details beyond what is stored on the order
 * row
 */
@Controller
public class OrderGraphQLController {

    private final AuthServiceClient authServiceClient;

    /**
     * Constructor
     */
    public OrderGraphQLController(AuthServiceClient authServiceClient) {
        this.authServiceClient = authServiceClient;
    }

    /**
     * Loads buyer details from auth-service, with a fallback when the call fails
     */
    @SchemaMapping(typeName = "Order", field = "buyer")
    public BuyerView buyer(Order order) {
        try {
            AuthServiceClient.UserDto user = authServiceClient.getUserById(order.getBuyerId());
            return BuyerView.fromUser(user);
        } catch (RuntimeException ex) {
            return BuyerView.fallback(order.getBuyerId());
        }
    }

    /**
     * Maps order item snapshot fields to the GraphQL Product shape
     */
    @SchemaMapping(typeName = "OrderItem", field = "product")
    public ProductView product(OrderItem item) {
        return new ProductView(
                item.getProductId(),
                item.getProductName(),
                item.getUnitPrice().doubleValue());
    }

    public record BuyerView(Long id, String email, String firstName, String lastName,
            java.util.List<Role> roles, String createdAt) {

        /**
         * Builds a buyer view from auth-service user data
         */
        static BuyerView fromUser(AuthServiceClient.UserDto user) {
            return new BuyerView(
                    user.id(),
                    user.email(),
                    user.firstName(),
                    user.lastName(),
                    user.roles().stream().map(Role::valueOf).toList(),
                    user.createdAt());
        }

        /**
         * Returns placeholder buyer data when auth-service is unavailable
         */
        static BuyerView fallback(Long id) {
            return new BuyerView(
                    id,
                    "buyer-" + id + "@marketplace.local",
                    "Buyer",
                    String.valueOf(id),
                    java.util.List.of(Role.BUYER),
                    java.time.LocalDateTime.now().toString());
        }
    }

    /**
     * GraphQL product shape built from order item snapshot data
     */
    public record ProductView(Long id, String name, Double price) {
    }
}
