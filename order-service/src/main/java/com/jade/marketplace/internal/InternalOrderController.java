package com.jade.marketplace.internal;

import org.springframework.security.access.prepost.PreAuthorize;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.jade.marketplace.order.FulfillmentStatus;
import com.jade.marketplace.order.Order;
import com.jade.marketplace.order.OrderFulfillment;
import com.jade.marketplace.order.OrderFulfillmentRepository;
import com.jade.marketplace.order.OrderItem;
import com.jade.marketplace.order.OrderRepository;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller exposes seller-specific order data for
 * seller-service
 * to build the seller dashboard via OrderServiceClient
 */
@RestController
@RequestMapping("/internal/orders")
public class InternalOrderController {

    private final OrderRepository orderRepository;
    private final OrderFulfillmentRepository fulfillments;

    public InternalOrderController(OrderRepository orderRepository, OrderFulfillmentRepository fulfillments) {
        this.orderRepository = orderRepository;
        this.fulfillments = fulfillments;
    }

    /**
     * Returns all orders that contain items sold by the given seller profile
     */
    @GetMapping("/by-seller/{sellerProfileId}")
    @PreAuthorize("hasAuthority('SERVICE_seller-service')")
    public List<SellerOrderResponse> getOrdersBySeller(@PathVariable Long sellerProfileId) {
        Map<Long, FulfillmentStatus> recorded = fulfillments.findBySellerProfileId(sellerProfileId).stream()
                .collect(Collectors.toMap(OrderFulfillment::getOrderId, OrderFulfillment::getStatus));
        return orderRepository.findBySellerProfileIdOrderByCreatedAtDesc(sellerProfileId).stream()
                .map(order -> this.toResponse(order, FulfillmentStatus.of(recorded.get(order.getId()),
                        order.getStatus())))
                .toList();
    }

    /**
     * Maps an Order entity to the JSON response shape for seller dashboard views
     */
    private SellerOrderResponse toResponse(Order order, FulfillmentStatus fulfillment) {
        // map order items to SellerOrderItemResponse
        List<SellerOrderItemResponse> items = order.getItems().stream()
                .map(item -> this.toItemResponse(item))
                .toList();

        // map order to SellerOrderResponse
        return new SellerOrderResponse(
                order.getId(),
                order.getStatus().name(),
                fulfillment.name(),
                order.getCreatedAt(),
                items);
    }

    /**
     * Maps one order line item to the seller dashboard item response shape
     */
    private SellerOrderItemResponse toItemResponse(OrderItem item) {
        // map order item to SellerOrderItemResponse
        return new SellerOrderItemResponse(
                item.getProductId(),
                item.getProductName(),
                item.getSellerProfileId(),
                item.getQuantity(),
                item.getUnitPrice());
    }
}
