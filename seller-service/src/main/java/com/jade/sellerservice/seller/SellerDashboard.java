package com.jade.sellerservice.seller;

import java.math.BigDecimal;
import java.util.List;

import com.jade.sellerservice.client.CatalogServiceClient;
import com.jade.sellerservice.client.OrderServiceClient;

/**
 * Summary data for a seller dashboard
 */
public record SellerDashboard(
                /**
                 * Orders that include at least one item sold by this seller
                 * Loaded from order-service over HTTP
                 */
                List<OrderServiceClient.SellerOrderDto> orders,
                /**
                 * Products owned by this seller
                 * Loaded from catalog-service over HTTP
                 */
                List<CatalogServiceClient.ProductSummaryDto> products,
                BigDecimal totalRevenue,
                long totalOrders,
                long pendingFulfillmentCount) {
}
