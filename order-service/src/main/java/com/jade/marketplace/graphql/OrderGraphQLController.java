package com.jade.marketplace.graphql;

import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.stereotype.Controller;

import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderItem;
import com.jade.marketplace.user.Role;

/**
 * GraphQL controller — resolves nested fields on GraphQL types when the client
 * requests extra data beyond what the root query returns
 * This controller fills in buyer and product details on Order and OrderItem for
 * the GraphQL schema
 * 
 * The following functions are not called from Java code directly, but Spring
 * GraphQL will call them automatically when the GraphQL query is executed
 * There are 2 layers:
 * Root query/mutation by OrderQuery, OrderMutation ran when client calls
 * findAllOrders or findOrderById
 * Nested field resolver by OrderGraphQLController ran when client asks for
 * buyer on Order or product on OrderItem
 * 
 * Flow:
 * Client sends GraphQL req
 * Order.Query.findAllOrders or OrderMutation.placeOrder()
 * Returns Order / OrderItem from db
 * Spring looks at what fields the client requested
 * If query includes "buyer {...}" -> calls buyer(order)
 * When buyer() is called, schema says every Order has a buyer: User!, so Spring
 * calls buyer(order) to build BuyerView
 * If query does not include buyer{...} -> buyer() is not called
 */
@Controller
public class OrderGraphQLController {

    /**
     * Resolves Order.buyer when the GraphQL query asks for nested buyer fields
     */
    @SchemaMapping(typeName = "Order", field = "buyer")
    public BuyerView buyer(Order order) {
        return new BuyerView(order.getBuyerId());
    }

    /**
     * Resolves OrderItem.product when the GraphQL query asks for nested product
     * fields
     */
    @SchemaMapping(typeName = "OrderItem", field = "product")
    public ProductView product(OrderItem item) {
        return new ProductView(item.getProductId(), item.getProductName());
    }

    /**
     * View class for Order.buyer
     * 
     * @param id - the id of the buyer
     */
    public record BuyerView(Long id) {
        public String getEmail() {
            return "buyer-" + id + "@marketplace.local";
        }

        public String getFirstName() {
            return "Buyer";
        }

        public String getLastName() {
            return String.valueOf(id);
        }

        public java.util.List<Role> getRoles() {
            return java.util.List.of(Role.BUYER);
        }

        public String getCreatedAt() {
            return java.time.LocalDateTime.now().toString();
        }
    }

    /**
     * View class for OrderItem.product
     * 
     * @param id   - the id of the product
     * @param name - the name of the product
     */
    public record ProductView(Long id, String name) {
        public Double getPrice() {
            return 0.0;
        }
    }
}
