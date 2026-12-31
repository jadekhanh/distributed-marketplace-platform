package com.jade.sellerservice.seller;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.sellerservice.client.CatalogServiceClient;
import com.jade.sellerservice.client.OrderServiceClient;

@Service
public class SellerDashboardService {

    private final SellerService sellerService;
    private final OrderServiceClient orderServiceClient;
    private final CatalogServiceClient catalogServiceClient;

    public SellerDashboardService(SellerService sellerService, OrderServiceClient orderServiceClient,
            CatalogServiceClient catalogServiceClient) {
        this.sellerService = sellerService;
        this.orderServiceClient = orderServiceClient;
        this.catalogServiceClient = catalogServiceClient;
    }

    /**
     * Builds the seller dashboard from catalog products and order-service order
     * data
     */
    public SellerDashboard getDashboard() {
        SellerProfile sellerProfile = sellerService.getSellerProfile();
        Long sellerProfileId = Objects.requireNonNull(sellerProfile.getId());

        var products = catalogServiceClient.getProductsBySeller(sellerProfileId);
        var orders = orderServiceClient.getOrdersBySeller(sellerProfileId);

        BigDecimal totalRevenue = calculateSellerRevenue(orders, sellerProfileId);
        long pendingFulfillmentCount = orders.stream()
                // a multi-seller order stays CONFIRMED after this seller has shipped their part
                .filter(order -> "CONFIRMED".equals(order.status())
                        && (order.fulfillmentStatus() == null || "PENDING".equals(order.fulfillmentStatus())))
                .count();

        return new SellerDashboard(orders, products, totalRevenue, orders.size(), pendingFulfillmentCount);
    }

    /**
     * Sums subtotals for this seller's items on confirmed, shipped, or delivered
     * orders
     */
    private BigDecimal calculateSellerRevenue(List<OrderServiceClient.SellerOrderDto> orders,
            @NonNull Long sellerProfileId) {
        return orders.stream() // get all orders
                .filter(order -> "CONFIRMED".equals(order.status()) // filter for confirmed, shipped, or delivered
                                                                    // orders
                        || "SHIPPED".equals(order.status())
                        || "DELIVERED".equals(order.status()))
                .flatMap(order -> order.items().stream()) // flatten all line items from those orders
                .filter(item -> item.sellerProfileId().equals(sellerProfileId)) // keep only this seller's items
                .map(OrderServiceClient.SellerOrderItemDto::getItemSubtotal) // get price x quantity per item
                .reduce(BigDecimal.ZERO, BigDecimal::add); // add everything into total revenue
    }
}
